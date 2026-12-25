# Security guidelines

This project moves live camera and microphone data between Android devices and an OBS host. Treat room access, signaling, transport security, the OBS control interface, and release artifacts as security boundaries.

## Current deployment requirements

- The signaling Worker currently accepts connections to `/ws` without authentication. Room names and `role` are client supplied, and the default room is `meeting`. Treat room names as public routing identifiers, not passwords. Do not use the shared default room for private sessions or put personal information in room names or display names.
- Before offering private or production meetings, add server-verified room credentials and role authorization to signaling. Use short-lived, high-entropy room tokens; verify host and participant permissions on every connection and relay; rate limit connection attempts and messages; cap message sizes; validate message types and fields; and reject unauthorized peer targets. Do not rely on a hard-to-guess room name alone.
- Use `wss://` signaling endpoints only. Keep room credentials out of URLs where possible because URLs can be logged. Never log tokens, passwords, raw SDP/ICE payloads, or stream content.
- The app uses SRT and can establish direct UDP or WebRTC DataChannel paths. Do not assume SRT is encrypted: enable and verify SRT encryption with managed keys before sending sensitive media. Confirm the direct UDP path has equivalent confidentiality and integrity, or disable it for sensitive deployments. WebRTC DataChannels use DTLS, but signaling still needs authenticated peer authorization.
- Bind OBS WebSocket to loopback (`127.0.0.1:4455`) unless a secured remote setup is required. Enable a strong OBS WebSocket password. Do not expose OBS WebSocket directly to the internet, and do not pass its password on a command line where process listings or shell history can expose it; prefer a protected environment or secret store.

## Development and release rules

- Keep secrets out of source, Git history, logs, screenshots, CI output, and Android resources. Use environment secrets or an approved secret manager; rotate anything accidentally exposed.
- Validate all external input at the boundary: room codes, names, peer IDs, SDP, ICE candidates, ports, URLs, and message sizes. Apply strict bounds before allocating resources or forwarding data.
- Preserve least privilege. CI should use read-only repository permissions except in the release job. Pin third-party actions to reviewed immutable revisions for production workflows, and update dependencies deliberately.
- Review dependency changes and run the language-native checks: Go tests and vet, Android tests and lint, and Worker tests or syntax checks. Test malformed signaling, unauthorized roles, reconnect races, resource exhaustion, and disconnect cleanup.
- Keep OBS and the bridge on supported versions, restrict host firewall access to required ports, and monitor connection failures and abuse without recording media or credentials.
- For a suspected vulnerability, do not open a public issue with exploit details or secrets. Contact the project maintainers privately, include affected versions and a minimal reproduction, and allow time for a fix before public disclosure.

## Release checklist

- [ ] Private deployments have authenticated room access and server-side host/client authorization.
- [ ] Media confidentiality is configured and verified on every enabled transport path.
- [ ] OBS WebSocket is local-only or protected by a reviewed secure network configuration and a strong password.
- [ ] Tests cover authorization failures, malformed and oversized messages, reconnects, and cleanup.
- [ ] No credentials, personal data, or sensitive signaling payloads appear in the release or logs.
