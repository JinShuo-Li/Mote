from __future__ import annotations

import httpx
import pytest

from mote_agent.config import Settings
from mote_agent.web import WebError, WebService


def make_settings(**overrides) -> Settings:
    values = {
        "web_enabled": True,
        "search_base_url": "http://127.0.0.1:8888",
        "web_allow_private": True,
        "web_timeout_s": 3,
    }
    values.update(overrides)
    return Settings(**values)


def test_search_parses_searxng_results() -> None:
    async def scenario() -> None:
        def handler(request: httpx.Request) -> httpx.Response:
            assert request.url.path == "/search"
            assert request.url.params["q"] == "杭州天气"
            return httpx.Response(
                200,
                json={
                    "results": [
                        {
                            "title": "<b>杭州天气</b>",
                            "url": "https://example.com/weather",
                            "content": "今天 <i>晴</i>，25 度",
                        }
                    ]
                },
            )

        service = WebService(make_settings(), transport=httpx.MockTransport(handler))
        result = await service.search("杭州天气", device_id="d1", turn_id="t1")
        assert result["results"][0]["title"] == "杭州天气"
        assert "晴" in result["results"][0]["snippet"]

        cached = await service.search("杭州天气", device_id="d1", turn_id="t1")
        assert cached["cached"] is True

    import asyncio

    asyncio.run(scenario())


def test_search_falls_back_to_bing_rss() -> None:
    async def scenario() -> None:
        rss = (
            '<?xml version="1.0" encoding="utf-8"?>'
            "<rss><channel><item>"
            "<title>杭州天气</title>"
            "<link>https://example.com/weather</link>"
            "<description>今天晴，25 度</description>"
            "</item></channel></rss>"
        )

        def handler(request: httpx.Request) -> httpx.Response:
            if request.url.host == "127.0.0.1":
                return httpx.Response(200, json={"results": []})
            assert request.url.host == "cn.bing.com"
            assert request.url.params["format"] == "rss"
            return httpx.Response(
                200,
                text=rss,
                headers={"content-type": "application/rss+xml"},
            )

        service = WebService(make_settings(), transport=httpx.MockTransport(handler))
        result = await service.search("杭州天气", device_id="d1", turn_id="t1")
        assert result["provider"] == "bing_rss"
        assert result["results"][0]["url"] == "https://example.com/weather"
        assert "25" in result["results"][0]["snippet"]

        # The fallback result must be usable by web_fetch in the same turn.
        assert service._is_allowed("d1", "t1", "https://example.com/weather")

    import asyncio

    asyncio.run(scenario())


def test_fetch_extracts_html_text() -> None:
    async def scenario() -> None:
        def handler(request: httpx.Request) -> httpx.Response:
            return httpx.Response(
                200,
                headers={"content-type": "text/html; charset=utf-8"},
                text=(
                    "<html><head><title>示例页面</title><style>x{}</style></head>"
                    "<body><h1>标题</h1><p>正文内容</p><script>bad()</script></body></html>"
                ),
            )

        service = WebService(make_settings(), transport=httpx.MockTransport(handler))
        result = await service.fetch(
            "https://93.184.216.34/page",
            device_id="d1",
            turn_id="t1",
            user_text="看看 https://93.184.216.34/page",
        )
        assert result["title"] == "示例页面"
        assert "正文内容" in result["text"]
        assert "bad" not in result["text"]

    import asyncio

    asyncio.run(scenario())


def test_fetch_rejects_url_not_in_turn() -> None:
    async def scenario() -> None:
        service = WebService(make_settings())
        with pytest.raises(WebError):
            await service.fetch(
                "https://93.184.216.34/page",
                device_id="d1",
                turn_id="t1",
                user_text="没有链接",
            )

    import asyncio

    asyncio.run(scenario())


def test_fetch_rejects_cross_host_redirect() -> None:
    async def scenario() -> None:
        def handler(request: httpx.Request) -> httpx.Response:
            if request.url.path == "/start":
                return httpx.Response(302, headers={"location": "https://evil.example/x"})
            return httpx.Response(200, text="secret")

        service = WebService(make_settings(), transport=httpx.MockTransport(handler))
        with pytest.raises(WebError):
            await service.fetch(
                "https://93.184.216.34/start",
                device_id="d1",
                turn_id="t1",
                user_text="https://93.184.216.34/start",
            )

    import asyncio

    asyncio.run(scenario())


def test_fetch_enforces_size_limit() -> None:
    async def scenario() -> None:
        def handler(request: httpx.Request) -> httpx.Response:
            return httpx.Response(
                200,
                headers={"content-type": "text/plain"},
                content=b"x" * 4096,
            )

        service = WebService(
            make_settings(web_max_bytes=1024),
            transport=httpx.MockTransport(handler),
        )
        with pytest.raises(WebError):
            await service.fetch(
                "https://93.184.216.34/big",
                device_id="d1",
                turn_id="t1",
                user_text="https://93.184.216.34/big",
            )

    import asyncio

    asyncio.run(scenario())


def test_private_targets_are_rejected() -> None:
    async def scenario() -> None:
        service = WebService(make_settings(web_allow_private=False))
        for url in (
            "http://127.0.0.1/",
            "http://10.0.0.1/",
            "http://169.254.169.254/latest/meta-data",
            "http://100.64.0.1/",
        ):
            with pytest.raises(WebError):
                await service._validate_public_target(url)

    import asyncio

    asyncio.run(scenario())


def test_disabled_tools_fail_clearly() -> None:
    async def scenario() -> None:
        service = WebService(make_settings(web_enabled=False))
        with pytest.raises(WebError):
            await service.search("test", device_id="d1", turn_id="t1")
        with pytest.raises(WebError):
            await service.fetch(
                "https://93.184.216.34/",
                device_id="d1",
                turn_id="t1",
                user_text="https://93.184.216.34/",
            )

    import asyncio

    asyncio.run(scenario())
