# Changelog

## 2.2.0

- Add `CursorStatus`, `peekStatus`, `peekOrNull`, `BufferKind`, and `releaseMark` with identity-based `Mark` equality.
- Fix buffered/seekable cursor edge cases including CRLF tracking, checkpoint replay, capture boundaries, compact bounds, peek overflow, and UTF-16 BOM ordering on replay.

## 2.1.0

- Add JavaScript browser/Node targets for in-memory character input and spans. JVM/Android
  reader/channel factories remain explicitly unsupported on JavaScript, as on Native.

## 1.2.0

- Add complete README, user guide, API-reference notes, troubleshooting, and development
  documentation.
- Expand KDoc for the public character input, span, default parser, text-metric, and JVM/Android
  input APIs.
