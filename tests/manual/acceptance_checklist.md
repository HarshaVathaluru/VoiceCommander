# Acceptance Test Checklist - AI Voice Commander

## Milestone 1 Acceptance Gates
- [x] Workspace inspection completed and prerequisites documented.
- [x] Python 3.11 environment configured with `.venv`.
- [x] FastAPI backend running on Windows with health check `/health` returning `200 OK`.
- [x] In-memory temporary session manager operational (no persistent database or vector store).
- [x] Strict allowlisted computer executor operational (disallows arbitrary shell, PowerShell, cmd, eval).
- [x] Deterministic risk classifier operational (identifies high-risk keywords and requires operator confirmation).
- [x] Screen observation capture using MSS into memory (no disk file persistence).
- [x] Emergency stop and cancellation controls tested and verified to immediately halt actions.
- [x] 17 automated unit and integration tests passing.
- [x] Live Notepad prototype test endpoint `/api/test/notepad-prototype` verified.

## Milestone 2 - 8 Checklist
- [x] Configurable wake phrase engine ("Hey Commander" / push-to-talk).
- [x] Natural speech intent reasoning with prompt injection defense.
- [x] Operator approval modal workflow.
- [x] Action outcome verification loop (Observe -> Plan -> Validate -> Act -> Observe -> Verify).
- [x] Zero disk persistence for voice audio and screenshots.

