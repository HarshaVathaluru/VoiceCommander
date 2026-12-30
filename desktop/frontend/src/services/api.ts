import {
  AgentStatus,
  ScreenPreviewData,
  CommandExecutionResult,
  ApprovalToken,
  MicDevice,
  VoiceSettings,
  WsEvent,
} from '../types';

function resolveEndpoints(): { baseUrl: string; wsUrl: string } {
  // Optional override when the frontend is hosted on Vercel and connects to a remote/tunneled backend
  const envUrl = (import.meta as any).env?.VITE_BACKEND_URL as string | undefined;
  if (envUrl && envUrl.trim()) {
    const cleaned = envUrl.trim().replace(/\/+$/, '');
    const wsBase = cleaned.replace(/^https:/i, 'wss:').replace(/^http:/i, 'ws:');
    return {
      baseUrl: cleaned,
      wsUrl: `${wsBase}/ws/events`,
    };
  }
  if (typeof window !== 'undefined') {
    const { protocol, host } = window.location;
    if ((protocol === 'http:' || protocol === 'https:') && !host.includes(':5173')) {
      const wsProto = protocol === 'https:' ? 'wss:' : 'ws:';
      return {
        baseUrl: `${protocol}//${host}`,
        wsUrl: `${wsProto}//${host}/ws/events`,
      };
    }
  }
  return {
    baseUrl: 'http://127.0.0.1:8000',
    wsUrl: 'ws://127.0.0.1:8000/ws/events',
  };
}

const { baseUrl: BASE_URL, wsUrl: WS_URL } = resolveEndpoints();

export class ApiService {
  static async checkHealth(): Promise<boolean> {
    try {
      const res = await fetch(`${BASE_URL}/health`, {
        signal: AbortSignal.timeout(2000),
      });
      return res.ok;
    } catch {
      return false;
    }
  }

  static async getStatus(): Promise<AgentStatus> {
    const res = await fetch(`${BASE_URL}/api/status`);
    if (!res.ok) throw new Error('Failed to fetch status');
    return res.json();
  }

  static async getNetworkInfo(): Promise<{
    host: string;
    port: number;
    lan_ip: string;
    mobile_url: string;
    local_url: string;
    lan_enabled: boolean;
  }> {
    const res = await fetch(`${BASE_URL}/api/network/info`);
    if (!res.ok) throw new Error('Failed to fetch network info');
    return res.json();
  }

  static async getScreenPreview(overlay: boolean = false, fresh: boolean = false): Promise<ScreenPreviewData> {
    const res = await fetch(`${BASE_URL}/api/screen/preview?overlay=${overlay}&fresh=${fresh}`);
    if (!res.ok) throw new Error('Failed to fetch screen preview');
    return res.json();
  }

  static async getScreenElements(): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/screen/elements`);
    if (!res.ok) throw new Error('Failed to fetch screen elements');
    return res.json();
  }

  static async getMonitors(): Promise<{ monitors: any[] }> {
    const res = await fetch(`${BASE_URL}/api/screen/monitors`);
    if (!res.ok) throw new Error('Failed to fetch monitors');
    return res.json();
  }

  static async selectMonitor(monitorIndex: number): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/screen/select-monitor`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ monitor_index: monitorIndex }),
    });
    return res.json();
  }

  static async sendCommand(
    text: string,
    approvalToken?: ApprovalToken,
  ): Promise<CommandExecutionResult> {
    const res = await fetch(`${BASE_URL}/api/command/text`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ command: text, approval_token: approvalToken }),
    });
    if (!res.ok) throw new Error(`Server error (${res.status})`);
    return res.json();
  }

  static async sendVoiceCommand(
    transcript: string,
    approvalToken?: ApprovalToken,
  ): Promise<CommandExecutionResult> {
    const res = await fetch(`${BASE_URL}/api/command/voice`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ command: transcript, approval_token: approvalToken }),
    });
    if (!res.ok) throw new Error(`Server error (${res.status})`);
    return res.json();
  }

  static async stopSpeaking(): Promise<void> {
    await fetch(`${BASE_URL}/api/voice/stop-speaking`, { method: 'POST' }).catch(() => {});
  }

  static async sendApprovalDecision(
    token: ApprovalToken,
    approved: boolean,
  ): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/action/approve`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ token, approved }),
    });
    if (!res.ok) throw new Error('Approval submission failed');
    return res.json();
  }

  static async pause(): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/controls/pause`, { method: 'POST' });
    return res.json();
  }

  static async resume(): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/controls/resume`, { method: 'POST' });
    return res.json();
  }

  static async cancel(): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/controls/cancel`, { method: 'POST' });
    return res.json();
  }

  static async emergencyStop(): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/controls/emergency-stop`, { method: 'POST' });
    return res.json();
  }

  static async resetEmergency(): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/controls/reset-emergency`, { method: 'POST' });
    return res.json();
  }

  static async setMute(muted: boolean): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/controls/mute`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ muted }),
    });
    return res.json();
  }

  static async setPushToTalk(active: boolean): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/controls/push-to-talk`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ active }),
    });
    return res.json();
  }

  static async listMicDevices(): Promise<{ devices: MicDevice[]; default_index: number | null }> {
    const res = await fetch(`${BASE_URL}/api/voice/devices`);
    if (!res.ok) throw new Error('Failed to list mic devices');
    return res.json();
  }

  static async selectMicDevice(deviceIndex: number | null): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/voice/select-device`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ device_index: deviceIndex }),
    });
    return res.json();
  }

  static async clearSession(): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/session/clear`, { method: 'POST' });
    return res.json();
  }

  static async getSettings(): Promise<VoiceSettings> {
    const res = await fetch(`${BASE_URL}/api/settings`);
    if (!res.ok) throw new Error('Failed to fetch settings');
    return res.json();
  }

  static async updateSettings(settings: Partial<VoiceSettings>): Promise<any> {
    const res = await fetch(`${BASE_URL}/api/settings`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(settings),
    });
    return res.json();
  }
}

type WsListener = (event: WsEvent) => void;

export class VoiceEventSocket {
  private ws: WebSocket | null = null;
  private listeners: WsListener[] = [];
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private shouldReconnect = true;
  private reconnectDelay = 1500;

  connect(): void {
    this.shouldReconnect = true;
    this._open();
  }

  disconnect(): void {
    this.shouldReconnect = false;
    if (this.reconnectTimer) clearTimeout(this.reconnectTimer);
    if (this.ws) {
      this.ws.close();
      this.ws = null;
    }
  }

  subscribe(listener: WsListener): () => void {
    this.listeners.push(listener);
    return () => {
      this.listeners = this.listeners.filter((l) => l !== listener);
    };
  }

  private _open(): void {
    try {
      this.ws = new WebSocket(WS_URL);

      this.ws.onopen = () => {
        this.reconnectDelay = 1500;
      };

      this.ws.onmessage = (ev) => {
        try {
          const event: WsEvent = JSON.parse(ev.data);
          this.listeners.forEach((l) => l(event));
        } catch {
          // ignore malformed event
        }
      };

      this.ws.onclose = () => {
        this.ws = null;
        if (this.shouldReconnect) {
          this.reconnectTimer = setTimeout(() => {
            this.reconnectDelay = Math.min(this.reconnectDelay * 1.5, 10000);
            this._open();
          }, this.reconnectDelay);
        }
      };

      this.ws.onerror = () => {
        // onclose handles reconnect
      };
    } catch {
      // ignore invalid URL
    }
  }
}

export const voiceSocket = new VoiceEventSocket();
