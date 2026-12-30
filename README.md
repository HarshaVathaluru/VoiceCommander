# AI Voice Commander - Universal Desktop Operator

**AI Voice Commander** is a production-grade Windows 10/11 desktop application that acts as an intelligent computer operator taking natural-language spoken and text instructions from a commander.

The agent listens, perceives the active desktop in memory, formulates a strictly bounded action plan, deterministically validates safety and risk, executes real mouse/keyboard controls, verifies the resulting visual state, speaks a concise confirmation, and waits for the next instruction.

---

## Key Architecture & Core Principles

- **No Hardcoded Commands**: Understands diverse phrasing through speech transcription and intent reasoning (e.g. *"launch Notepad"*, *"open a text editor"*, *"can you start Notepad"* all resolve to the same safe intent).
- **No Hardcoded Coordinates**: Dynamically captures and analyzes screen frames in RAM; coordinates are checked for freshness before execution.
- **Strictly Allowlisted Computer Execution**: Model outputs structured JSON action proposals only. Arbitrary shell, Python, CMD, PowerShell, or eval execution is strictly rejected by deterministic validators.
- **Deterministic Risk Engine & Approvals**: High-risk operations (deletion, file destruction, emailing, publishing, payments, administrative actions) require explicit operator confirmation via a bound approval modal before execution.
- **Immediate Emergency Controls**: Pause, Resume, Cancel, and an authoritative Emergency Stop that immediately cancels in-flight actions and purges execution queues.
- **Zero Disk Persistence (Privacy by Design)**: Screenshots, voice audio buffers, and temporary session context are kept strictly in RAM and purged on session clear, exit, or timeout.

---

## Project Structure

```
VoiceCommander/
├── desktop/
│   ├── electron/
│   │   ├── main.ts              # Secure Electron main process (context isolation, sandbox)
│   │   └── preload.ts           # Safe allowlisted preload bridge
│   └── frontend/
│       ├── public/
│       ├── src/
│       │   ├── components/
│       │   │   ├── AgentStatus.tsx     # Live agent state & connection indicator
│       │   │   ├── VoiceControls.tsx   # Continuous voice & mute controls
│       │   │   ├── ScreenPreview.tsx   # Live in-memory desktop stream with freshness
│       │   │   ├── CommandPanel.tsx    # Natural language command panel & Notepad demo
│       │   │   └── ApprovalDialog.tsx  # High-risk operator approval modal
│       │   ├── services/
│       │   │   └── api.ts              # Typed client for FastAPI orchestrator
│       │   ├── types/
│       │   │   └── index.ts            # Frontend-backend type contracts
│       │   ├── App.tsx                 # Command center dashboard
│       │   ├── main.tsx
│       │   └── index.css
│       ├── index.html
│       ├── vite.config.ts
│       └── package.json
├── backend/
│   ├── api/
│   │   └── routes.py            # Typed REST endpoints (health, status, controls, demo)
│   ├── computer/
│   │   ├── mouse_controller.py  # Bounds-checked mouse clicks, scrolls, movements
│   │   ├── keyboard_controller.py # Keystroke & text input with failsafe protection
│   │   ├── window_controller.py # Controlled app launching & window focus
│   │   └── executor.py          # Action orchestrator with abort checks
│   ├── perception/
│   │   ├── screen_capture.py    # MSS in-memory capture (zero disk writes)
│   │   ├── visual_processor.py  # OpenCV element detection & spatial mapping
│   │   └── uia_inspector.py     # Windows UI Automation metadata reader
│   ├── planning/
│   │   └── planner.py           # Observe -> Plan -> Validate -> Act -> Observe -> Verify
│   ├── reasoning/
│   │   ├── gemini_provider.py   # Hybrid cloud Gemini + local offline intent resolver
│   │   └── schema.py            # Strict Pydantic Action Proposal schema
│   ├── safety/
│   │   ├── emergency.py         # Pause, Resume, Cancel, Emergency Stop state machine
│   │   ├── risk_classifier.py   # Deterministic low/medium/high risk classifier
│   │   └── validator.py         # Command injection & parameter allowlist validator
│   ├── session/
│   │   └── in_memory_store.py   # Temporary RAM-only context manager
│   ├── verification/
│   │   └── verifier.py          # Post-action outcome verification engine
│   ├── voice/
│   │   ├── wake_word.py         # Configurable wake phrase engine ("Hey Commander")
│   │   ├── speech_to_text.py    # In-memory speech transcription
│   │   └── text_to_speech.py    # Windows SAPI.SpVoice / pyttsx3 output
│   ├── config.py                # Environment configuration loader
│   └── main.py                  # FastAPI server entry point
├── tests/
│   ├── unit/                    # Safety, validator, risk, session tests
│   ├── integration/             # End-to-end API and prototype tests
│   └── manual/
│       └── acceptance_checklist.md
├── requirements.txt
├── package.json
└── README.md
```

---

## Installation & Setup on Windows

### 1. Prerequisites
- Windows 10 or 11 (64-bit)
- Python 3.11 (installed in `.venv`)
- Node.js (v20+) and npm

### 2. Python Virtual Environment Setup
```powershell
# Create virtual environment if not already present
python -m venv .venv

# Activate virtual environment
.\.venv\Scripts\Activate.ps1

# Install backend dependencies
pip install -r requirements.txt
```

### 3. Frontend & Electron Setup
```powershell
# Install frontend dependencies
cd desktop/frontend
npm install
cd ../..

# Install root Electron dependencies
npm install
```

---

## Running the Application

### Start Backend Orchestrator
```powershell
# Run FastAPI backend on port 8000
.\.venv\Scripts\python.exe -m uvicorn backend.main:app --host 127.0.0.1 --port 8000
```
- Health Check: `http://127.0.0.1:8000/health`
- Interactive API Docs: `http://127.0.0.1:8000/docs`

### Start Frontend Dashboard (Dev Mode)
```powershell
cd desktop/frontend
npm run dev
```
Open `http://localhost:5173` in any browser or launch Electron.

### Start Desktop Shell (Electron)
```powershell
npm run build:electron
npm start
```

---

## Automated Verification & Test Results

Run all unit and integration test suites:
```powershell
.\.venv\Scripts\python.exe -m pytest tests -v
```

### Verified Test Summary (17 Passed):
- `tests/integration/test_backend_api.py::test_health_endpoint` **PASSED**
- `tests/integration/test_backend_api.py::test_status_endpoint` **PASSED**
- `tests/integration/test_backend_api.py::test_screen_preview_endpoint` **PASSED**
- `tests/integration/test_backend_api.py::test_pause_resume_emergency_stop_endpoints` **PASSED**
- `tests/integration/test_backend_api.py::test_session_clear_endpoint` **PASSED**
- `tests/integration/test_backend_api.py::test_ambiguous_command_requests_clarification` **PASSED**
- `tests/unit/test_risk_classifier.py::test_low_risk_classification` **PASSED**
- `tests/unit/test_risk_classifier.py::test_high_risk_classification_keywords` **PASSED**
- `tests/unit/test_risk_classifier.py::test_approval_token_validation_and_expiration` **PASSED**
- `tests/unit/test_safety_and_validator.py::test_allowlisted_actions_accepted` **PASSED**
- `tests/unit/test_safety_and_validator.py::test_reject_arbitrary_unallowlisted_action` **PASSED**
- `tests/unit/test_safety_and_validator.py::test_reject_dangerous_command_injection` **PASSED**
- `tests/unit/test_safety_and_validator.py::test_stale_screen_coordinates_rejected` **PASSED**
- `tests/unit/test_session_lifecycle.py::test_session_memory_boundedness` **PASSED**
- `tests/unit/test_session_lifecycle.py::test_session_clear_purges_ram` **PASSED**
- `tests/unit/test_session_lifecycle.py::test_emergency_controls_transitions` **PASSED**

---

## Live Notepad Prototype Acceptance Demo
To run the live Windows desktop Notepad verification:
```powershell
.\.venv\Scripts\python.exe -u -c "import asyncio; from backend.api.routes import run_notepad_prototype_test; print(asyncio.run(run_notepad_prototype_test()))"
```
Or click the **"Run Notepad Prototype Demo"** button directly on the dashboard UI.
The agent opens Notepad, types the test sentence via real Windows input events, captures the screen in RAM, and verifies the outcome.

