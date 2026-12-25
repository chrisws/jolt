# Jolt Desktop UI - Reference Documentation

## Overview

The Jolt Desktop UI is a JavaFX WebView wrapper that launches the Jolt server and displays the web interface in a native desktop window. This provides a desktop-like experience without requiring a browser.

## Quick Start

```bash
# Build and run desktop UI
./build.sh ui --home /path/to/codebase --log-level WARN

# Or with custom port
./build.sh ui --home /path/to/codebase --port 8080 --log-level WARN
```

## Architecture

### Components

1. **JoltDesktop.java** - Main JavaFX Application class
   - Starts Javalin server in background daemon thread
   - Polls server readiness via HTTP (up to 30 seconds)
   - Opens WebView window pointing to localhost
   - Handles window close → JVM shutdown

2. **JoltDesktopLauncher.java** - Classpath-safe launcher
   - Avoids JavaFX module system warnings
   - Delegates to JoltDesktop.main()

3. **ServerBootstrap.java** - Existing server initialization
   - Builds indexes, wires services, starts web server
   - Called by JoltDesktop in background thread

### Key Features

- **Readonly mode by default** - No authentication required (perfect for local desktop use)
- **Custom context menu** - WebView's default menu disabled, web app's custom menu works
- **App icon** - Loads favicon.svg as window icon
- **Configurable logging** - Respects --log-level flag (defaults to INFO)

## Command Reference

### build.sh Commands

```bash
./build.sh              # Build server JAR
./build.sh build        # Build server JAR
./build.sh run          # Start Jolt server (headless)
./build.sh ui           # Start Jolt desktop UI (JavaFX WebView)
./build.sh dev          # Run from source with live-reload
./build.sh index        # Force full re-index, then start server
```

### Desktop UI Options

```bash
--home <dir>           # Codebase root (default: CWD)
--port <port>          # Listen port (default: 9000)
--host <addr>          # Bind address (default: localhost)
--index <dir>          # Lucene index directory
--log-level <lvl>      # TRACE|DEBUG|INFO|WARN|ERROR
--readonly             # Read-only mode (default: true for desktop)
--reindex              # Force re-index
```

## Known Limitations

### Clipboard

The web app uses `navigator.clipboard.writeText()` which may not work in JavaFX WebView. This is a known limitation of the WebView implementation.

**Workaround:** If clipboard is critical, consider:
- Adding JavaFX-native copy buttons
- Using JavaFX's clipboard API instead of web Clipboard API
- Opening links in external browser

### JavaFX Module Warning

When running from classpath, you may see:
```
WARNING: Unsupported JavaFX configuration: classes were loaded from 'unnamed module'
```

This is harmless. The app works correctly. To eliminate the warning, you'd need to use `--module-path` with extracted JavaFX jars, but this is complex for a POC.

## Dependencies

Added to pom.xml:
- `org.openjfx:javafx-controls:21.0.6`
- `org.openjfx:javafx-web:21.0.6`

## File Structure

```
server/
├── src/main/java/com/jolt/
│   ├── JoltDesktop.java          # Main desktop app
│   ├── JoltDesktopLauncher.java  # Classpath launcher
│   ├── JoltApp.java              # CLI server (existing)
│   └── ServerBootstrap.java      # Server initialization
├── src/main/resources/static/
│   └── favicon.svg               # App icon
└── target/
    └── jolt.jar                  # Built JAR
```

## Future Enhancements

### Potential Features

1. **Window management**
   - Remember window size/position
   - Multiple windows/tabs
   - Fullscreen mode

2. **Keyboard shortcuts**
   - Ctrl+C/V for copy/paste
   - F5 to refresh
   - Ctrl+T for new tab
   - Ctrl+W to close tab

3. **Native integration**
   - File dialogs (open/save)
   - System tray integration
   - Native menu bar
   - Drag & drop files

4. **External links**
   - Open links in external browser
   - Handle mailto: links
   - Custom protocol handlers

5. **Developer tools**
   - F12 for dev console
   - Network inspector
   - Console logging

6. **Clipboard support**
   - Native copy/paste via JavaFX API
   - Rich text copy support
   - Image copy support

## Troubleshooting

### App doesn't start

1. Check Java version: `java -version` (needs 21+)
2. Check Maven build: `./build.sh build`
3. Check for port conflicts: `lsof -i :9000`

### WebView shows blank page

1. Check server logs for errors
2. Verify server is running: `curl http://localhost:9000/api/status`
3. Check firewall settings

### Context menu not working

1. Ensure WebView's default menu is disabled (already done in code)
2. Check browser console for JavaScript errors
3. Verify context-menu.js is loaded

### Icon not showing

1. SVG icons may not render in all OS title bars
2. Convert to PNG if needed: `convert favicon.svg favicon.png`
3. Update code to load PNG instead

## Testing Checklist

- [ ] App launches without errors
- [ ] Window title shows "Jolt"
- [ ] App icon displays (if supported by OS)
- [ ] Server starts and WebView loads
- [ ] Context menu shows custom options (Go to Definition, Find References, etc.)
- [ ] Logging is minimal (WARN level by default)
- [ ] Window close properly shuts down JVM

## References

- JavaFX Documentation: https://openjfx.io/
- Javalin Documentation: https://javalin.io/
- WebView API: javafx.scene.web.WebView
- Clipboard API: https://developer.mozilla.org/en-US/docs/Web/API/Clipboard

---

**Last Updated:** 2026-01-15
**Status:** POC Complete - Ready for testing and enhancement