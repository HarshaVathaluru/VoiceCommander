export type AgentState =
  | 'IDLE'
  | 'LISTENING'
  | 'OBSERVING'
  | 'PLANNING'
  | 'AWAITING_APPROVAL'
  | 'EXECUTING'
  | 'VERIFYING'
  | 'PAUSED'
  | 'STOPPED';

export type VoiceState =
  | 'IDLE'
  | 'LISTENING'
  | 'CAPTURING'
  | 'TRANSCRIBING'
  | 'EXECUTING'
  | 'SPEAKING'
  | 'PAUSED'
  | 'STOPPED';

export type VoiceEngineMode = 'live' | 'whisper';

export type PipelineStage =
  | 'IDLE'
  | 'LISTENING'
  | 'OBSERVING'
  | 'PLANNING'
  | 'AWAITING_APPROVAL'
  | 'EXECUTING'
  | 'VERIFYING'
  | 'SPEAKING';

export interface SessionInfo {
  session_id: string;
  active_task: string | null;
  turn_count: number;
  has_pending_approval: boolean;
  last_observation_timestamp: string | null;
}

export interface AgentStatus {
  state: AgentState;
  is_emergency_stopped: boolean;
  is_cancelled: boolean;
  is_paused: boolean;
  last_event: string;
  session: SessionInfo;
  wake_phrase: string;
  is_muted: boolean;
  voice_state?: VoiceState | string;
  mic_level_dbfs?: number;
}

export interface ScreenPreviewData {
  preview_url: string;
  active_window: string | null;
  freshness_age_sec: number;
  overlay_active?: boolean;
}

export interface MonitorInfo {
  index: number;
  left: number;
  top: number;
  width: number;
  height: number;
  is_primary: boolean;
  dpi_scale: number;
}

export interface ScreenElement {
  type: string;
  text?: string;
  left: number;
  top: number;
  width: number;
  height: number;
  center_x: number;
  center_y: number;
  confidence: number;
}

export interface ScreenElementsResponse {
  freshness_age_sec: number;
  element_count: number;
  text_count: number;
  elements: ScreenElement[];
  active_window: any;
}

export interface ApprovalToken {
  token_id: string;
  action: string;
  target: {
    description: string;
    application?: string;
  };
  parameters: Record<string, any>;
  issued_at: number;
  expires_at: number;
  approved: boolean;
}

export interface ExecutionActionItem {
  action: string;
  execution_success: boolean;
  message: string;
  url?: string;
  verification: {
    status: string;
    message: string;
    active_window?: string;
  };
}

export interface CommandExecutionResult {
  status: string;
  user_intent?: string;
  actions?: ExecutionActionItem[];
  clarification_question?: string;
  approval_token?: ApprovalToken;
  risk_level?: string;
  risk_reason?: string;
  reason?: string;
}

export interface MicDevice {
  index: number;
  name: string;
  channels: number;
  is_default: boolean;
}

export interface VoiceSettings {
  wake_phrase: string;
  voice_enabled: boolean;
  tts_enabled?: boolean;
  gemini_model?: string;
  has_gemini_key?: boolean;
  speech_model_size?: string;
  mic_device_index?: number;
}

export interface WsEvent {
  event: string;
  ts?: number;
  data?: any;
}

export interface ConversationEntry {
  id: string;
  role: 'user' | 'assistant' | 'system';
  text: string;
  ts: number;
  source?: 'voice' | 'text' | 'live';
  intent?: string;
  status?: string;
  verificationStatus?: string;
  verificationMessage?: string;
  actionName?: string;
  linkUrl?: string;
  fallbackLinkUrl?: string;
}

export interface ToastItem {
  id: string;
  message: string;
  kind: 'info' | 'success' | 'warning' | 'error';
}
