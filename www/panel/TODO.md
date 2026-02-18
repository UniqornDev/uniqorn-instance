# TODO: Panel Improvements Found During ES6 Migration

Logic improvements and cleanup opportunities noted during the faithful ES6 migration.
These are NOT bugs — the migration preserved all existing behavior exactly.

## login.js
- `checkAccess()` method is a stub that always returns `true` (line ~55). Implement actual token validation or remove if unnecessary.
- The `force_provider` localStorage key is not set (unlike the client login which sets it). Verify if OIDC provider selection is needed.

## security.js
- In `showConsumer()` the `rotate` error handler references `error` variable but the arrow function parameter is unnamed `() =>` (line ~568 in original). This is a pre-existing bug — the error handler won't display the actual error message.
- The `editGroups()` and `editRoles()` methods navigate the DOM by ordinal index (`querySelectorAll("section > ol")[1]` and `[0]`). This is fragile if sections are reordered. Consider using data attributes or IDs.

## endpoints.js
- `addEndpoint_review()`: the drag-and-drop handler only accepts `.java` files. Consider also accepting `.txt` for pasted code.
- Workspace name validation uses `beforeinput` event which may not fire in all browsers for paste operations. The server-side regex check is the real guard.

## metrics.js
- `clearMetrics()` and `downloadMetrics()` pass `name` to `Translator.get()` but `name` is the global `window.name`, not a meaningful value. Same issue exists in troubleshoot.js for `clearLogs()` and `downloadLogs()`. These were pre-existing bugs.
- Chart.js is loaded dynamically per-page visit. Consider loading it once in template.js alongside Prism if metrics is a commonly used page.

## troubleshoot.js
- Same `name` variable bug as metrics.js in `clearLogs()` and `downloadLogs()` translator calls.
- WebSocket protocol extraction `location.protocol.replace(/^http/i, "ws")` works but could use a simpler ternary: `location.protocol === 'https:' ? 'wss:' : 'ws:'`.

## General
- Some pages use `var self = this` inside class methods. Since these are now proper class methods, arrow functions or `.bind(this)` could replace `self` references. Low priority — current pattern works fine.
- Consider adding `async hide()` with cleanup to pages that don't currently implement it (reduces memory leaks from lingering event listeners).
- The `filter()` method is duplicated across security.js, endpoints.js, env.js, and storage.js with minor variations. Could be extracted to a shared utility.
