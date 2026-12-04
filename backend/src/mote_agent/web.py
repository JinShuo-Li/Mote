"""Read-only web tools: SearXNG search and guarded page fetching.

All requests are made by the Raspberry Pi, never by the phone. The service is
deliberately small (httpx + the standard library) so it stays friendly to a
4 GB ARM64 node.
"""

from __future__ import annotations

import asyncio
import ipaddress
import logging
import re
import socket
import time
import xml.etree.ElementTree as ET
from html.parser import HTMLParser
from typing import Any
from urllib.parse import urljoin, urlparse

import httpx

from mote_agent.config import Settings

logger = logging.getLogger(__name__)

USER_AGENT = "MoteAgent/0.1 (+https://github.com/JinShuo-Li/Mote)"
REDIRECT_STATUSES = {301, 302, 303, 307, 308}
ALLOWED_CONTENT_TYPES = (
    "text/html",
    "application/xhtml+xml",
    "text/plain",
    "application/json",
    "text/markdown",
)
TAILSCALE_CGNAT = ipaddress.ip_network("100.64.0.0/10")
MAX_REDIRECTS = 3
ALLOWED_URL_TTL_S = 30 * 60


class WebError(RuntimeError):
    """A user-facing web tool failure (never leaks internals)."""


class _TextExtractor(HTMLParser):
    SKIP_TAGS = {"script", "style", "noscript", "svg", "canvas", "iframe"}

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self._skip_depth = 0
        self._in_title = False
        self.title_parts: list[str] = []
        self.parts: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        lower = tag.lower()
        if lower in self.SKIP_TAGS:
            self._skip_depth += 1
        elif lower == "title":
            self._in_title = True

    def handle_startendtag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        return

    def handle_endtag(self, tag: str) -> None:
        lower = tag.lower()
        if lower in self.SKIP_TAGS and self._skip_depth:
            self._skip_depth -= 1
        elif lower == "title":
            self._in_title = False

    def handle_data(self, data: str) -> None:
        if self._skip_depth:
            return
        if self._in_title:
            self.title_parts.append(data)
        else:
            self.parts.append(data)

    @property
    def title(self) -> str:
        return re.sub(r"\s+", " ", " ".join(self.title_parts)).strip()

    @property
    def text(self) -> str:
        return re.sub(r"\s+", " ", " ".join(self.parts)).strip()


def _strip_html(value: str) -> str:
    parser = _TextExtractor()
    try:
        parser.feed(value)
        parser.close()
        return parser.text
    except Exception:
        return re.sub(r"<[^>]+>", " ", value)


def _normalize_url(raw: str) -> str:
    value = raw.strip()
    parsed = urlparse(value)
    scheme = parsed.scheme.lower()
    if scheme not in ("http", "https"):
        raise WebError("Only http/https URLs are allowed")
    if parsed.username or parsed.password:
        raise WebError("URL must not contain credentials")
    if not parsed.hostname:
        raise WebError("URL is missing a hostname")
    port = parsed.port or (443 if scheme == "https" else 80)
    if port not in (80, 443):
        raise WebError("Only ports 80 and 443 are allowed")
    cleaned = parsed._replace(fragment="")
    return cleaned.geturl()


def _url_host(url: str) -> str:
    return (urlparse(url).hostname or "").lower()


def _urls_in_text(text: str) -> list[str]:
    found = re.findall(r"https?://[^\s<>\"']+", text)
    return [item.rstrip(".,;:!?)]}") for item in found]


class WebService:
    def __init__(
        self,
        settings: Settings,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self.settings = settings
        self._transport = transport
        self._cache: dict[str, tuple[float, dict[str, Any]]] = {}
        self._allowed: dict[tuple[str, str], tuple[float, set[str], set[str]]] = {}

    # ------------------------------------------------------------------ security
    async def _validate_public_target(self, url: str) -> None:
        if self.settings.web_allow_private:
            return
        parsed = urlparse(url)
        host = parsed.hostname
        if not host:
            raise WebError("URL is missing a hostname")
        port = parsed.port or (443 if parsed.scheme == "https" else 80)
        try:
            infos = await asyncio.to_thread(
                socket.getaddrinfo,
                host,
                port,
                type=socket.SOCK_STREAM,
            )
        except OSError as exc:
            raise WebError("Could not resolve target hostname") from exc
        for info in infos:
            address = info[4][0].split("%", 1)[0]
            try:
                ip = ipaddress.ip_address(address)
            except ValueError:
                continue
            if ip in TAILSCALE_CGNAT or not ip.is_global:
                raise WebError("Access to private, loopback, or reserved addresses is denied")

    def _remember_urls(
        self,
        device_id: str,
        turn_id: str,
        urls: list[str],
    ) -> None:
        key = (device_id, turn_id)
        now = time.monotonic()
        current = self._allowed.get(key)
        if current is None or now - current[0] > ALLOWED_URL_TTL_S:
            current = (now, set(), set())
        exact, hosts = current[1], current[2]
        for raw in urls:
            try:
                normalized = _normalize_url(raw)
            except WebError:
                continue
            exact.add(normalized)
            hosts.add(_url_host(normalized))
        self._allowed[key] = (now, exact, hosts)

    def _is_allowed(self, device_id: str, turn_id: str, url: str) -> bool:
        current = self._allowed.get((device_id, turn_id))
        if current is None or time.monotonic() - current[0] > ALLOWED_URL_TTL_S:
            return False
        exact, hosts = current[1], current[2]
        return _normalize_url(url) in exact or _url_host(url) in hosts

    def _client(self, *, follow_redirects: bool = False) -> httpx.AsyncClient:
        kwargs: dict[str, Any] = {
            "timeout": httpx.Timeout(self.settings.web_timeout_s),
            "headers": {
                "User-Agent": USER_AGENT,
                "Accept": "text/html,application/xhtml+xml,text/plain,application/json;q=0.8",
            },
            "follow_redirects": follow_redirects,
        }
        if self._transport is not None:
            kwargs["transport"] = self._transport
        if self.settings.web_proxy:
            kwargs["proxy"] = self.settings.web_proxy
        return httpx.AsyncClient(**kwargs)

    # -------------------------------------------------------------------- search
    def _search_endpoint(self) -> str:
        base = self.settings.search_base_url.strip().rstrip("/")
        if not base:
            raise WebError("MOTE_SEARCH_BASE_URL is not configured")
        parsed = urlparse(base)
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            raise WebError("Invalid search service URL")
        if not base.endswith("/search"):
            base += "/search"
        return base

    async def search(
        self,
        query: str,
        *,
        device_id: str,
        turn_id: str,
        max_results: int | None = None,
    ) -> dict[str, Any]:
        if not self.settings.web_enabled:
            raise WebError("Web search is disabled")
        if self.settings.search_provider == "none":
            raise WebError("Search provider is disabled")
        clean_query = " ".join(query.split())[:300]
        if not clean_query:
            raise WebError("Search query cannot be empty")
        limit = max(1, min(max_results or self.settings.web_max_results, 10))

        cache_key = f"search:{clean_query}:{limit}"
        cached = self._cached(cache_key)
        if cached is not None:
            return cached

        results: list[dict[str, str]] = []
        provider_used = ""
        last_error: WebError | None = None

        if self.settings.search_provider == "searxng":
            try:
                results = await self._searxng_search(clean_query, limit)
                provider_used = "searxng"
            except WebError as exc:
                last_error = exc
                logger.warning("searxng search failed: %s", exc)

        if not results and (
            self.settings.search_provider == "bing_rss"
            or self.settings.search_fallback == "bing_rss"
        ):
            try:
                results = await self._bing_rss_search(clean_query, limit)
                provider_used = "bing_rss"
            except WebError as exc:
                last_error = exc
                logger.warning("bing rss fallback failed: %s", exc)

        if not results and last_error is not None:
            raise last_error

        self._remember_urls(device_id, turn_id, [item["url"] for item in results])
        result = {
            "query": clean_query,
            "provider": provider_used or "none",
            "results": results,
            "cached": False,
        }
        self._store(cache_key, result)
        return result

    async def _searxng_search(self, query: str, limit: int) -> list[dict[str, str]]:
        params = {
            "q": query,
            "format": "json",
            "language": "en-US",
            "safesearch": "1",
            "pageno": "1",
        }
        try:
            async with self._client() as client:
                response = await client.get(self._search_endpoint(), params=params)
        except httpx.HTTPError as exc:
            raise WebError("Search service is temporarily unavailable") from exc
        if response.status_code != 200:
            raise WebError(f"Search service returned HTTP {response.status_code}")
        try:
            payload = response.json()
        except ValueError as exc:
            raise WebError(
                "Search service returned non-JSON content; ensure SearXNG json format is enabled"
            ) from exc

        results: list[dict[str, str]] = []
        for item in payload.get("results") or []:
            if not isinstance(item, dict):
                continue
            url = str(item.get("url") or "").strip()
            if not url:
                continue
            results.append(
                {
                    "title": _strip_html(str(item.get("title") or ""))[:200],
                    "url": url[:2000],
                    "snippet": _strip_html(str(item.get("content") or ""))[:300],
                },
            )
            if len(results) >= limit:
                break
        return results

    async def _bing_rss_search(self, query: str, limit: int) -> list[dict[str, str]]:
        endpoint = self.settings.bing_base_url.strip().rstrip("/") + "/search"
        parsed = urlparse(endpoint)
        if parsed.scheme != "https" or not parsed.hostname:
            raise WebError("Invalid Bing RSS URL")
        params = {"q": query, "format": "rss", "count": str(limit)}
        try:
            async with self._client(follow_redirects=True) as client:
                response = await client.get(endpoint, params=params)
        except httpx.HTTPError as exc:
            raise WebError("Bing search is temporarily unavailable") from exc
        if response.status_code != 200:
            raise WebError(f"Bing search returned HTTP {response.status_code}")
        try:
            root = ET.fromstring(response.text)
        except ET.ParseError as exc:
            raise WebError("Bing search returned unparseable content") from exc

        results: list[dict[str, str]] = []
        for item in root.iter("item"):
            link = (item.findtext("link") or "").strip()
            if not link:
                continue
            results.append(
                {
                    "title": _strip_html(item.findtext("title") or "")[:200],
                    "url": link[:2000],
                    "snippet": _strip_html(item.findtext("description") or "")[:300],
                },
            )
            if len(results) >= limit:
                break
        return results

    # --------------------------------------------------------------------- fetch
    async def fetch(
        self,
        url: str,
        *,
        device_id: str,
        turn_id: str,
        user_text: str = "",
        max_chars: int | None = None,
    ) -> dict[str, Any]:
        if not self.settings.web_enabled:
            raise WebError("Web fetch is disabled")
        self._remember_urls(device_id, turn_id, _urls_in_text(user_text))
        normalized = _normalize_url(url)
        if not self._is_allowed(device_id, turn_id, normalized):
            raise WebError(
                "URL is not from the current user message or search results; fetch denied"
            )
        limit = max(500, min(max_chars or self.settings.web_max_chars, 20_000))
        cache_key = f"fetch:{normalized}:{limit}"
        cached = self._cached(cache_key)
        if cached is not None:
            return cached

        result = await self._fetch_uncached(normalized, limit, device_id, turn_id)
        self._store(cache_key, result)
        return result

    async def _fetch_uncached(
        self,
        url: str,
        limit: int,
        device_id: str,
        turn_id: str,
    ) -> dict[str, Any]:
        current = url
        initial_host = _url_host(url)
        for _attempt in range(MAX_REDIRECTS + 1):
            await self._validate_public_target(current)
            try:
                async with self._client() as client, client.stream("GET", current) as response:
                    if response.status_code in REDIRECT_STATUSES:
                        location = response.headers.get("location")
                        if not location:
                            raise WebError("Redirect missing Location header")
                        next_url = _normalize_url(urljoin(current, location))
                        next_host = _url_host(next_url)
                        if next_host != initial_host and not self._is_allowed(
                            device_id, turn_id, next_url
                        ):
                            raise WebError("Cross-site redirect denied")
                        current = next_url
                        continue
                    if response.status_code >= 400:
                        raise WebError(f"Target page returned HTTP {response.status_code}")
                    content_type = (response.headers.get("content-type") or "").lower()
                    if not any(item in content_type for item in ALLOWED_CONTENT_TYPES):
                        raise WebError("Target page is not a readable text content type")
                    content_length = response.headers.get("content-length")
                    if content_length and int(content_length) > self.settings.web_max_bytes:
                        raise WebError("Target page exceeds size limit")
                    chunks: list[bytes] = []
                    total = 0
                    async for chunk in response.aiter_bytes():
                        total += len(chunk)
                        if total > self.settings.web_max_bytes:
                            raise WebError("Target page exceeds size limit")
                        chunks.append(chunk)
                    body = b"".join(chunks)
                    encoding = response.charset_encoding or "utf-8"
                    try:
                        text = body.decode(encoding, errors="replace")
                    except LookupError:
                        text = body.decode("utf-8", errors="replace")
                    title = ""
                    if "html" in content_type:
                        parser = _TextExtractor()
                        parser.feed(text)
                        parser.close()
                        title = parser.title
                        text = parser.text
                    else:
                        text = re.sub(r"\s+", " ", text).strip()
                    truncated = len(text) > limit
                    return {
                        "url": current,
                        "title": title[:300],
                        "text": text[:limit],
                        "content_type": content_type.split(";", 1)[0],
                        "truncated": truncated,
                        "fetched_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                        "cached": False,
                    }
            except httpx.HTTPError as exc:
                raise WebError("Failed to fetch target page") from exc
        raise WebError("Too many redirects")

    # --------------------------------------------------------------------- cache
    def _cached(self, key: str) -> dict[str, Any] | None:
        item = self._cache.get(key)
        if item is None:
            return None
        created, value = item
        if time.monotonic() - created > self.settings.web_cache_ttl_s:
            self._cache.pop(key, None)
            return None
        copied = dict(value)
        copied["cached"] = True
        return copied

    def _store(self, key: str, value: dict[str, Any]) -> None:
        if len(self._cache) > 100:
            self._cache.clear()
        self._cache[key] = (time.monotonic(), dict(value))
