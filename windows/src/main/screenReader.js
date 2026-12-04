const { execFile } = require("node:child_process");
const { computeScreenId, utcNow } = require("./protocol");

const SENSITIVE_PROCESSES = new Set([
  "lockapp",
  "credentialuibroker",
  "consent",
  "keepass",
  "keepassxc",
  "1password",
  "bitwarden",
  "lastpass",
  "dashlane",
  "enpass",
]);

const OWN_PROCESS_NAMES = new Set(["electron", "mote", "mote-desktop"]);

const PS_SCRIPT = `
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = 'SilentlyContinue'
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -AssemblyName System.Windows.Forms
Add-Type @"
using System;
using System.Runtime.InteropServices;
public class MoteWin32 {
  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);
}
"@

$hwnd = [MoteWin32]::GetForegroundWindow()
if ($hwnd -eq [IntPtr]::Zero) { exit 0 }

[uint32]$procId = 0
[void][MoteWin32]::GetWindowThreadProcessId($hwnd, [ref]$procId)
$proc = Get-Process -Id $procId -ErrorAction SilentlyContinue
$procName = if ($proc) { $proc.ProcessName } else { "" }

$screen = [System.Windows.Forms.Screen]::FromHandle($hwnd)
$bounds = if ($screen) { $screen.Bounds } else { [System.Windows.Forms.Screen]::PrimaryScreen.Bounds }

$root = [System.Windows.Automation.AutomationElement]::FromHandle($hwnd)
if ($null -eq $root) {
  @{
    app = @{ package = $procName; name = $procName }
    screen = @{ width = [int]$bounds.Width; height = [int]$bounds.Height; rotation = 0 }
    nodes = @()
    truncated = $false
    node_count = 0
    secure_window = $false
  } | ConvertTo-Json -Depth 5 -Compress
  exit 0
}

$title = [string]$root.Current.Name
$walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker
$queue = New-Object System.Collections.Queue
$queue.Enqueue($root)
$nodes = New-Object System.Collections.ArrayList
$totalVisited = 0
$maxNodes = 120
$maxVisit = 450

while ($queue.Count -gt 0 -and $nodes.Count -lt $maxNodes -and $totalVisited -lt $maxVisit) {
  $el = $queue.Dequeue()
  $totalVisited++
  try {
    $c = $el.Current
    if (-not $c.IsOffscreen) {
      $isPwd = [bool]$c.IsPassword
      $rawName = if ($isPwd) { "" } else { [string]$c.Name }
      if ($rawName.Length -gt 200) { $rawName = $rawName.Substring(0, 200) }
      $ctrlType = if ($c.ControlType) { $c.ControlType.ProgrammaticName -replace '^ControlType\.', '' } else { "" }
      $isEditable = ($ctrlType -eq 'Edit' -or $ctrlType -eq 'Document')
      $isClickable = ($ctrlType -in @('Button','Hyperlink','MenuItem','TabItem','CheckBox','RadioButton','ListItem','TreeItem','ComboBox'))
      $rect = $c.BoundingRectangle
      $hasRect = ($rect -ne [System.Windows.Rect]::Empty) -and ($rect.Width -gt 0) -and ($rect.Height -gt 0)
      if ($hasRect -and ($rawName -ne "" -or $isClickable -or $isEditable)) {
        $left = [int][Math]::Round($rect.Left)
        $top = [int][Math]::Round($rect.Top)
        $right = [int][Math]::Round($rect.Right)
        $bottom = [int][Math]::Round($rect.Bottom)
        [void]$nodes.Add(@{
          id = "n-$($nodes.Count + 1)"
          text = $rawName
          desc = ""
          class = $ctrlType
          clickable = $isClickable
          enabled = [bool]$c.IsEnabled
          editable = $isEditable
          focused = [bool]$c.HasKeyboardFocus
          password = $isPwd
          bounds = @{ left = $left; top = $top; right = $right; bottom = $bottom }
          center = @{ x = [int](($left + $right) / 2); y = [int](($top + $bottom) / 2) }
        })
      }
      $child = $walker.GetFirstChild($el)
      $childCount = 0
      while ($null -ne $child -and $childCount -lt 40) {
        $queue.Enqueue($child)
        $child = $walker.GetNextSibling($child)
        $childCount++
      }
    }
  } catch {
    # Skip transient UIA elements
  }
}

@{
  app = @{ package = $procName; name = if ($title) { $title.Substring(0, [Math]::Min(120, $title.Length)) } else { $procName } }
  screen = @{ width = [int]$bounds.Width; height = [int]$bounds.Height; rotation = 0 }
  nodes = @($nodes)
  truncated = ($queue.Count -gt 0 -or $nodes.Count -ge $maxNodes)
  node_count = $totalVisited
  secure_window = $false
} | ConvertTo-Json -Depth 6 -Compress
`;

function captureActiveWindow({ skipOwnWindow = true } = {}) {
  return new Promise((resolve) => {
    const encoded = Buffer.from(PS_SCRIPT, "utf16le").toString("base64");
    execFile(
      "powershell.exe",
      ["-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", encoded],
      { timeout: 4500, maxBuffer: 1024 * 1024, windowsHide: true },
      (err, stdout) => {
        if (err || !stdout || !stdout.trim()) {
          resolve(null);
          return;
        }
        try {
          const parsed = JSON.parse(stdout.trim());
          const pkg = String(parsed?.app?.package || "").trim();
          const lowered = pkg.toLowerCase();
          if (skipOwnWindow && OWN_PROCESS_NAMES.has(lowered)) {
            resolve({ skippedOwn: true });
            return;
          }
          const isSensitive = SENSITIVE_PROCESSES.has(lowered);
          const nodes = isSensitive ? [] : Array.isArray(parsed.nodes) ? parsed.nodes : [];
          const app = {
            package: pkg || "windows",
            name: String(parsed?.app?.name || pkg || "Desktop"),
          };
          const rawScreen = parsed.screen || {};
          const tree = {
            screen_id: computeScreenId(app, nodes),
            captured_at: utcNow(),
            app,
            screen: {
              width: Math.max(1, Number(rawScreen.width) || 1920),
              height: Math.max(1, Number(rawScreen.height) || 1080),
              rotation: Number(rawScreen.rotation) || 0,
            },
            nodes,
            truncated: isSensitive ? false : Boolean(parsed.truncated),
            node_count: isSensitive ? 0 : Number(parsed.node_count || nodes.length),
            secure_window: isSensitive,
          };
          resolve({ tree, foregroundApp: app });
        } catch {
          resolve(null);
        }
      },
    );
  });
}

module.exports = {
  captureActiveWindow,
  SENSITIVE_PROCESSES,
};
