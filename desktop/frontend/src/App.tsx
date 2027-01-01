import React, { useCallback, useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import {
  AgentStatus,
  ApprovalToken,
  ConversationEntry,
  MicDevice,
  PipelineStage,
  ToastItem,
  VoiceEngineMode,
  VoiceState,
  WsEvent,
} from './types';
import {
  ApiService,
  clearBackendUrl,
  getBackendUrl,
  setBackendUrl,
  testBackendConnection,
  voiceSocket,
} from './services/api';
import { isMobileBrowser, runWebCommanderFallback } from './services/webFallback';
import { useLiveSpeech, resolveSpeechLang } from './hooks/useLiveSpeech';
import { ASTRA_THEMES, AstraOrb } from './components/AstraOrb';
import { TransmissionStrip } from './components/TransmissionStrip';
import { ConversationStream } from './components/ConversationStream';
import { ScreenPreview } from './components/ScreenPreview';
import { ApprovalDialog } from './components/ApprovalDialog';
import { FloatingHUD } from './components/FloatingHUD';
import { PipWidget } from './components/PipWidget';

type DrawerTab = 'none' | 'vision' | 'settings';
type TurnMode = 'tap' | 'auto' | 'wake';
type TurnPhase = 'idle' | 'listening' | 'processing' | 'speaking';

let entrySeq = 0;
const nextId = (prefix: string) => `${prefix}_${Date.now()}_${++entrySeq}`;

export const App: React.FC = () => {
  const [status, setStatus] = useState<AgentStatus | null>(null);
  const [isConnected, setIsConnected] = useState<boolean>(false);
  const [pendingApproval, setPendingApproval] = useState<ApprovalToken | null>(null);

  // Astra turn-taking state machine
  const [turnMode, setTurnMode] = useState<TurnMode>('tap');
  const [turnPhase, setTurnPhase] = useState<TurnPhase>('idle');
  const [liveLevelDbfs, setLiveLevelDbfs] = useState<number>(-100);
  const [liveVoiceState, setLiveVoiceState] = useState<VoiceState | string>('IDLE');
  const [liveTranscript, setLiveTranscript] = useState<string>('');
  const [interimTranscript, setInterimTranscript] = useState<string>('');
  const [pipelineStage, setPipelineStage] = useState<PipelineStage | string>('IDLE');
  const [pipelineDetail, setPipelineDetail] = useState<string>('');

  // Assistant conversation feed (in-memory only)
  const [entries, setEntries] = useState<ConversationEntry[]>([]);
  const [commandInput, setCommandInput] = useState<string>('');
  const [isSubmitting, setIsSubmitting] = useState<boolean>(false);

  // Engine & UX settings
  const [engineMode, setEngineMode] = useState<VoiceEngineMode>(() => {
    if (typeof window !== 'undefined') {
      const w = window as any;
      if (w.SpeechRecognition || w.webkitSpeechRecognition) return 'live';
    }
    return 'whisper';
  });
  const [isLiveMuted, setIsLiveMuted] = useState<boolean>(false);
  const [isPttPressed, setIsPttPressed] = useState<boolean>(false);
  const [activeDrawer, setActiveDrawer] = useState<DrawerTab>('none');
  const [toasts, setToasts] = useState<ToastItem[]>([]);
  const [pipWinInstance, setPipWinInstance] = useState<Window | null>(null);

  // Settings drawer state
  const [devices, setDevices] = useState<MicDevice[]>([]);
  const [selectedDevice, setSelectedDevice] = useState<number | null>(null);
  const [wakePhraseInput, setWakePhraseInput] = useState<string>('Hey Commander');
  const [speechLang, setSpeechLang] = useState<string>(() => {
    try {
      return localStorage.getItem('vc_speech_lang') || 'auto';
    } catch {
      return 'auto';
    }
  });
  const [modelInfo, setModelInfo] = useState<{ model?: string; gemini?: string; hasKey?: boolean }>({});
  const [ttsEnabled, setTtsEnabled] = useState<boolean>(false);
  const ttsEnabledRef = useRef<boolean>(false);
  ttsEnabledRef.current = ttsEnabled;
  const [networkInfo, setNetworkInfo] = useState<{
    lan_ip: string;
    mobile_url: string;
    lan_enabled: boolean;
  } | null>(null);
  const [backendUrlInput, setBackendUrlInput] = useState<string>(() => getBackendUrl());
  const isConnectedRef = useRef<boolean>(false);
  isConnectedRef.current = isConnected;
  const isInsecureLan =
    typeof window !== 'undefined' &&
    window.isSecureContext === false &&
    window.location.hostname !== 'localhost' &&
    window.location.hostname !== '127.0.0.1';

  // Refs for stable closures inside WS / timers
  const isSubmittingRef = useRef(isSubmitting);
  isSubmittingRef.current = isSubmitting;
  const engineModeRef = useRef(engineMode);
  engineModeRef.current = engineMode;
  const turnModeRef = useRef(turnMode);
  turnModeRef.current = turnMode;
  const turnPhaseRef = useRef(turnPhase);
  turnPhaseRef.current = turnPhase;
  const isLiveMutedRef = useRef(isLiveMuted);
  isLiveMutedRef.current = isLiveMuted;
  const speakingFallbackTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const interruptedAtRef = useRef<number>(0);
  const lastAssistantTextRef = useRef<{ text: string; ts: number }>({ text: '', ts: 0 });
  const cameraInputRef = useRef<HTMLInputElement | null>(null);
  const isMobile = isMobileBrowser();

  const pushToast = useCallback((message: string, kind: ToastItem['kind'] = 'info') => {
    const id = nextId('toast');
    setToasts((prev) => [...prev.slice(-3), { id, message, kind }]);
    setTimeout(() => {
      setToasts((prev) => prev.filter((t) => t.id !== id));
    }, 3200);
  }, []);

  const addEntry = useCallback((entry: Omit<ConversationEntry, 'id' | 'ts'>) => {
    setEntries((prev) => [
      ...prev.slice(-49),
      { ...entry, id: nextId(entry.role), ts: Date.now() },
    ]);
  }, []);

  const fetchStatus = useCallback(async () => {
    try {
      const data = await ApiService.getStatus();
      setStatus(data);
      setIsConnected(true);
    } catch {
      setIsConnected(false);
    }
  }, []);

  const clearSpeakingFallback = useCallback(() => {
    if (speakingFallbackTimerRef.current) {
      clearTimeout(speakingFallbackTimerRef.current);
      speakingFallbackTimerRef.current = null;
    }
  }, []);

  /**
   * Finishes the current speaking/processing turn and transitions cleanly:
   * - In `auto` or `wake` mode: re-opens the mic for the next single turn!
   * - In `tap` mode: stops cleanly in `idle` until user taps Orb / SPACE again!
   */
  const finishTurn = useCallback(() => {
    clearSpeakingFallback();
    if (isLiveMutedRef.current) {
      setTurnPhase('idle');
      setLiveVoiceState('MUTED');
      setPipelineStage('IDLE');
      return;
    }
    if (turnModeRef.current === 'auto' || turnModeRef.current === 'wake') {
      setTurnPhase('listening');
      setLiveVoiceState('LISTENING');
      setPipelineStage('IDLE');
    } else {
      setTurnPhase('idle');
      setLiveVoiceState('IDLE');
      setPipelineStage('IDLE');
    }
  }, [clearSpeakingFallback]);

  const handleCommandOutcome = useCallback((res: any) => {
    if (!res) return;

    if (res.confirmation_resolved) {
      setPendingApproval(null);
    }

    if (res.status === 'AWAITING_CLARIFICATION' && res.clarification_question) {
      addEntry({
        role: 'assistant',
        text: res.clarification_question,
        intent: res.user_intent,
        status: res.status,
      });
      return;
    }

    if (res.status === 'APPROVAL_REQUIRED' && res.approval_token) {
      setPendingApproval(res.approval_token);
      return;
    }

    if (res.status === 'VALIDATION_FAILED') {
      addEntry({
        role: 'assistant',
        text: res.reason || 'Blocked by safety validator.',
        status: res.status,
        verificationStatus: 'FAILURE',
      });
      pushToast(res.reason || 'Blocked for safety', 'warning');
      return;
    }

    if (res.status === 'STOPPED') {
      pushToast('Emergency stop is active', 'error');
      return;
    }

    if (res.actions && res.actions.length > 0) {
      // Pick the most informative action (e.g. final respond step in a multi-step flow)
      const respondAct = [...res.actions].reverse().find((a: any) => a.action === 'respond');
      const primaryAct = respondAct || res.actions[res.actions.length - 1];
      const msg = primaryAct.message || primaryAct.verification?.message || 'Done.';
      addEntry({
        role: 'assistant',
        text: msg,
        intent: res.user_intent,
        actionName: res.actions.length > 1 ? `${res.actions.length} steps` : primaryAct.action,
        status: res.status,
        verificationStatus: primaryAct.verification?.status,
        verificationMessage: primaryAct.verification?.message,
        linkUrl: primaryAct.url,
        fallbackLinkUrl: primaryAct.fallback_url,
      });
    }
  }, [addEntry, pushToast]);

  // Execute one single completed voice turn from browser Web Speech API
  const handleTurnComplete = useCallback(async (transcript: string) => {
    const cleaned = transcript.trim();
    if (!cleaned) {
      finishTurn();
      return;
    }

    // Prevent TTS self-echo loop in Auto Turn mode (ignore mic picking up assistant's own "I heard: ..." speech)
    const low = cleaned.toLowerCase().replace(/[^a-z0-9\s]/g, '');
    const lastSpoken = lastAssistantTextRef.current;
    if (
      Date.now() - lastSpoken.ts < 15000 &&
      low.startsWith('i heard') &&
      lastSpoken.text.includes('i heard')
    ) {
      finishTurn();
      return;
    }

    // Immediately cut mic and lock turn to processing
    setTurnPhase('processing');
    setLiveVoiceState('TRANSCRIBING');
    setLiveTranscript(transcript);
    setInterimTranscript('');
    addEntry({ role: 'user', text: transcript, source: 'live' });
    setPipelineStage('PLANNING');
    setPipelineDetail(`Understanding: ${transcript}`);

    const execWebFallback = async (cmd: string) => {
      const { result, openUrl, triggerCamera } = await runWebCommanderFallback(cmd);
      handleCommandOutcome(result);
      if (triggerCamera) {
        cameraInputRef.current?.click();
      } else if (openUrl && typeof window !== 'undefined') {
        if (/^(intent|tel|sms|mailto|geo):/i.test(openUrl) || !/^https?:/i.test(openUrl)) {
          window.location.href = openUrl;
        } else {
          window.open(openUrl, '_blank', 'noopener,noreferrer');
        }
      }
      // Give Android Chrome ~600ms cooldown after releasing the previous mic session
      setTimeout(() => finishTurn(), isMobile ? 600 : 280);
    };

    try {
      if (!isConnectedRef.current) {
        await execWebFallback(cleaned);
        return;
      }
      const res = await ApiService.sendVoiceCommand(transcript);
      handleCommandOutcome(res);

      // Action-only mode (default): NO spoken reply — return straight to ready/listening cleanly!
      if (!ttsEnabledRef.current) {
        clearSpeakingFallback();
        setTimeout(() => {
          finishTurn();
        }, 350);
        return;
      }

      const replyText = res?.actions?.length
        ? ([...res.actions].reverse().find((a: any) => a.action === 'respond') || res.actions[res.actions.length - 1])?.message || ''
        : res?.clarification_question || '';
      if (replyText) {
        lastAssistantTextRef.current = { text: replyText.toLowerCase(), ts: Date.now() };
      }

      // Give TTS enough time based on reply length (WS LISTENING event cuts this instantly when SAPI finishes)
      const fallbackMs = Math.min(14000, Math.max(4500, replyText.length * 85));
      setTurnPhase('speaking');
      setLiveVoiceState('SPEAKING');
      setPipelineStage('SPEAKING');
      clearSpeakingFallback();
      speakingFallbackTimerRef.current = setTimeout(() => {
        if (turnPhaseRef.current === 'speaking') {
          finishTurn();
        }
      }, fallbackMs);
    } catch (err: any) {
      // Seamless dynamic Web/Mobile fallback when backend is unreachable or returns 405
      const { result, openUrl, triggerCamera } = await runWebCommanderFallback(cleaned);
      handleCommandOutcome(result);
      if (triggerCamera) {
        cameraInputRef.current?.click();
      } else if (openUrl && typeof window !== 'undefined') {
        if (openUrl.startsWith('intent:') || openUrl.startsWith('tel:') || openUrl.startsWith('sms:') || openUrl.startsWith('mailto:')) {
          window.location.href = openUrl;
        } else {
          window.open(openUrl, '_blank', 'noopener,noreferrer');
        }
      }
      finishTurn();
    } finally {
      if (isConnectedRef.current) fetchStatus();
    }
  }, [addEntry, clearSpeakingFallback, fetchStatus, finishTurn, handleCommandOutcome, pushToast]);

  // Only actively listen when it's strictly the user's turn!
  const shouldLiveMicRun =
    engineMode === 'live' &&
    !isLiveMuted &&
    !status?.is_emergency_stopped &&
    !status?.is_paused &&
    turnPhase === 'listening';

  const liveSpeech = useLiveSpeech({
    active: shouldLiveMicRun,
    lang: speechLang,
    wakePhrase: status?.wake_phrase || 'Hey Commander',
    requireWakeWord: turnMode === 'wake',
    silenceCutMs: 1350,
    maxTurnMs: 12000,
    onTurnComplete: handleTurnComplete,
    onInterimTranscript: (text) => {
      setInterimTranscript(text);
      if (text) {
        setLiveVoiceState('CAPTURING');
        setLiveLevelDbfs(-22 + Math.random() * 10);
      }
    },
    onTurnTimeout: () => {
      if (turnModeRef.current === 'tap') {
        setTurnPhase('idle');
        setLiveVoiceState('IDLE');
      }
    },
    onError: (msg) => {
      pushToast(msg, 'warning');
      setTurnPhase('idle');
      setLiveVoiceState('IDLE');
      if (msg.toLowerCase().includes('denied')) {
        setIsLiveMuted(true);
      }
    },
  });

  // Fall back to Local Whisper if browser lacks Web Speech API
  useEffect(() => {
    if (engineMode === 'live' && !liveSpeech.isSupported) {
      setEngineMode('whisper');
    }
  }, [engineMode, liveSpeech.isSupported]);

  // Mute backend Whisper mic whenever browser Live Stream mode is selected (no double listening!)
  useEffect(() => {
    if (!isConnected) return;
    const shouldMuteBackend = engineMode === 'live' || isLiveMuted;
    ApiService.setMute(shouldMuteBackend).catch(() => {});
  }, [engineMode, isLiveMuted, isConnected]);

  // Subtle audio-reactive level animation while listening / speaking in Live mode
  useEffect(() => {
    if (engineMode !== 'live') return;
    if (turnPhase !== 'listening' && turnPhase !== 'speaking') {
      setLiveLevelDbfs(-100);
      return;
    }
    const timer = setInterval(() => {
      setLiveLevelDbfs(() => {
        if (interimTranscript) return -22 + Math.random() * 12;
        if (turnPhase === 'speaking') return -24 + Math.random() * 14;
        return -47 + Math.random() * 6;
      });
    }, 150);
    return () => clearInterval(timer);
  }, [engineMode, turnPhase, interimTranscript]);

  // WebSocket event stream & initial metadata fetch
  useEffect(() => {
    fetchStatus();
    ApiService.listMicDevices()
      .then((res) => {
        setDevices(res.devices);
        setSelectedDevice(res.default_index);
      })
      .catch(() => {});
    ApiService.getSettings()
      .then((res) => {
        if (res.wake_phrase) setWakePhraseInput(res.wake_phrase);
        if (typeof res.tts_enabled === 'boolean') setTtsEnabled(res.tts_enabled);
        setModelInfo({
          model: res.speech_model_size,
          gemini: res.gemini_model,
          hasKey: res.has_gemini_key,
        });
      })
      .catch(() => {});
    ApiService.getNetworkInfo()
      .then((info) => setNetworkInfo(info))
      .catch(() => {});

    // Recover cleanly when returning from another app/tab (fixes frozen mic on Android/iOS)
    const recoverOnReturn = () => {
      if (document.hidden) return;
      if (turnPhaseRef.current === 'processing' || turnPhaseRef.current === 'speaking') {
        clearSpeakingFallback();
        finishTurn();
      } else if (turnPhaseRef.current === 'listening' && turnModeRef.current === 'auto' && !isLiveMutedRef.current) {
        // Gently bounce turnPhase so Web Speech restarts cleanly on Android Chrome
        setTurnPhase('idle');
        setTimeout(() => {
          if (!document.hidden && turnModeRef.current === 'auto' && !isLiveMutedRef.current) {
            setTurnPhase('listening');
            setLiveVoiceState('LISTENING');
          }
        }, 420);
      }
    };
    document.addEventListener('visibilitychange', recoverOnReturn);
    window.addEventListener('pageshow', recoverOnReturn);

    // On mobile Vercel with no custom backend saved, skip 5s polling of unreachable localhost:8000
    const isVercelDefaultMobile =
      isMobile &&
      window.location.hostname.endsWith('.vercel.app') &&
      /127\.0\.0\.1|localhost/i.test(getBackendUrl());

    const interval = setInterval(() => {
      if (!isVercelDefaultMobile) fetchStatus();
    }, 5000);
    if (!isVercelDefaultMobile) {
      voiceSocket.connect();
    }

    const unsubscribe = voiceSocket.subscribe((msg: WsEvent) => {
      if (msg.event === 'connected') {
        setIsConnected(true);
        if (engineModeRef.current === 'whisper' && msg.data?.voice_state) {
          setLiveVoiceState(msg.data.voice_state);
        }
      } else if (msg.event === 'mic_level') {
        if (engineModeRef.current === 'whisper' && msg.data?.level_dbfs !== undefined) {
          setLiveLevelDbfs(msg.data.level_dbfs);
        }
      } else if (msg.event === 'voice_state_changed') {
        const st = msg.data?.state;
        if (!st) return;

        if (engineModeRef.current === 'live') {
          if (st === 'SPEAKING') {
            // Ignore late SPEAKING events fired right after user clicked Interrupt
            if (Date.now() - interruptedAtRef.current < 1500) return;
            clearSpeakingFallback();
            setTurnPhase('speaking');
            setLiveVoiceState('SPEAKING');
            setPipelineStage('SPEAKING');
          } else if (st === 'LISTENING' && turnPhaseRef.current === 'speaking') {
            // TTS finished speaking — now advance cleanly based on turn mode!
            finishTurn();
          }
        } else {
          setLiveVoiceState(st);
          if (st === 'SPEAKING') setPipelineStage('SPEAKING');
          else if (st === 'LISTENING') setPipelineStage((p) => (p === 'SPEAKING' ? 'IDLE' : p));
        }
      } else if (msg.event === 'pipeline_stage') {
        if (msg.data?.stage) setPipelineStage(msg.data.stage);
        setPipelineDetail(msg.data?.detail || '');
      } else if (msg.event === 'transcription') {
        if (msg.data?.text) {
          setLiveTranscript(msg.data.text);
          if (msg.data?.source !== 'text' && msg.data?.source !== 'voice') {
            addEntry({ role: 'user', text: msg.data.text, source: 'voice' });
          }
        }
      } else if (msg.event === 'command_result') {
        if (msg.data?.status && !isSubmittingRef.current && engineModeRef.current === 'whisper') {
          handleCommandOutcome(msg.data);
        }
      } else if (msg.event === 'approval_required') {
        if (msg.data?.token) setPendingApproval(msg.data.token);
      } else if (msg.event === 'agent_state_changed') {
        fetchStatus();
      }
    });

    return () => {
      clearInterval(interval);
      clearSpeakingFallback();
      document.removeEventListener('visibilitychange', recoverOnReturn);
      window.removeEventListener('pageshow', recoverOnReturn);
      unsubscribe();
      voiceSocket.disconnect();
    };
  }, [addEntry, clearSpeakingFallback, fetchStatus, finishTurn, handleCommandOutcome]);

  // Global SPACEBAR control:
  // - In Live mode: tap SPACE to start/cut current turn (like ChatGPT voice!)
  // - In Whisper mode: hold SPACE for Push-to-Talk
  useEffect(() => {
    const isTypingTarget = (el: EventTarget | null) =>
      el instanceof HTMLInputElement || el instanceof HTMLTextAreaElement || el instanceof HTMLSelectElement;

    const onKeyDown = (e: KeyboardEvent) => {
      if (e.code !== 'Space' || e.repeat || isTypingTarget(e.target)) return;
      e.preventDefault();

      if (engineModeRef.current === 'live') {
        handleOrbClick();
      } else {
        setIsPttPressed(true);
        ApiService.setPushToTalk(true).catch(() => {});
      }
    };

    const onKeyUp = (e: KeyboardEvent) => {
      if (e.code !== 'Space' || isTypingTarget(e.target)) return;
      if (engineModeRef.current === 'whisper') {
        e.preventDefault();
        setIsPttPressed(false);
        ApiService.setPushToTalk(false).catch(() => {});
      }
    };

    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('keyup', onKeyUp);
    return () => {
      window.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('keyup', onKeyUp);
    };
  });

  // Switch turn mode cleanly
  const selectTurnMode = (mode: TurnMode) => {
    setTurnMode(mode);
    setInterimTranscript('');
    clearSpeakingFallback();
    if (mode === 'tap') {
      setTurnPhase('idle');
      setLiveVoiceState('IDLE');
      pushToast('Tap to Talk: click orb or press SPACE for one turn', 'info');
    } else if (mode === 'auto') {
      setIsLiveMuted(false);
      setTurnPhase('listening');
      setLiveVoiceState('LISTENING');
      pushToast('Auto Turn: speaks, cuts on pause, replies, then listens again', 'info');
    } else {
      setIsLiveMuted(false);
      setTurnPhase('listening');
      setLiveVoiceState('LISTENING');
      pushToast(`Wake Word mode: say "${status?.wake_phrase || 'Hey Commander'}"`, 'info');
    }
  };

  // Orb click = exact ChatGPT Astra interaction!
  const handleOrbClick = async () => {
    if (status?.is_emergency_stopped) {
      await ApiService.resetEmergency();
      setIsLiveMuted(false);
      setTurnPhase('idle');
      setLiveVoiceState('IDLE');
      fetchStatus();
      pushToast('Emergency stop cleared', 'success');
      return;
    }

    if (engineMode === 'whisper') {
      const next = !isLiveMuted;
      setIsLiveMuted(next);
      await ApiService.setMute(next).catch(() => {});
      fetchStatus();
      pushToast(next ? 'Microphone muted' : 'Whisper listening', 'info');
      return;
    }

    // Barge-in if speaking OR processing → cut speech immediately & listen right away!
    if (turnPhase === 'speaking' || liveVoiceState === 'SPEAKING') {
      interruptedAtRef.current = Date.now();
      clearSpeakingFallback();
      setIsLiveMuted(false);
      setTurnPhase(turnMode === 'tap' ? 'idle' : 'listening');
      setLiveVoiceState(turnMode === 'tap' ? 'IDLE' : 'LISTENING');
      setPipelineStage('IDLE');
      await ApiService.stopSpeaking();
      pushToast('Interrupted', 'info');
      return;
    }

    // Currently listening → commit whatever was said or cancel cleanly!
    if (turnPhase === 'listening') {
      if (interimTranscript.trim()) {
        liveSpeech.forceCommitNow();
      } else {
        setTurnPhase('idle');
        setLiveVoiceState('IDLE');
        setInterimTranscript('');
        setPipelineStage('IDLE');
      }
      return;
    }

    // Idle → start a clean new turn!
    setIsLiveMuted(false);
    setInterimTranscript('');
    setTurnPhase('listening');
    setLiveVoiceState('LISTENING');
  };

  const handleToggleMute = async () => {
    const next = !isLiveMuted;
    setIsLiveMuted(next);
    if (next) {
      clearSpeakingFallback();
      setTurnPhase('idle');
      setInterimTranscript('');
      setLiveVoiceState('MUTED');
    } else {
      setTurnPhase(turnMode === 'tap' ? 'idle' : 'listening');
      setLiveVoiceState(turnMode === 'tap' ? 'IDLE' : 'LISTENING');
    }
    if (engineMode === 'whisper') {
      await ApiService.setMute(next).catch(() => {});
    }
    fetchStatus();
    pushToast(next ? 'Microphone muted' : 'Microphone ready', 'info');
  };

  const handleTextSubmit = async (e?: React.FormEvent) => {
    if (e) e.preventDefault();
    const cmd = commandInput.trim();
    if (!cmd || isSubmitting) return;

    // Cut active listening cleanly when user types a command
    if (turnPhase === 'listening') {
      setTurnPhase('processing');
      setInterimTranscript('');
    }
    clearSpeakingFallback();

    setCommandInput('');
    setIsSubmitting(true);
    setLiveTranscript(cmd);
    addEntry({ role: 'user', text: cmd, source: 'text' });

    try {
      if (!isConnectedRef.current) {
        const { result, openUrl, triggerCamera } = await runWebCommanderFallback(cmd);
        handleCommandOutcome(result);
        if (triggerCamera) {
          cameraInputRef.current?.click();
        } else if (openUrl && typeof window !== 'undefined') {
          if (openUrl.startsWith('intent:') || openUrl.startsWith('tel:') || openUrl.startsWith('sms:') || openUrl.startsWith('mailto:')) {
            window.location.href = openUrl;
          } else {
            window.open(openUrl, '_blank', 'noopener,noreferrer');
          }
        }
        finishTurn();
        return;
      }
      const res = await ApiService.sendCommand(cmd);
      handleCommandOutcome(res);
      if (ttsEnabledRef.current) {
        setTurnPhase('speaking');
        setLiveVoiceState('SPEAKING');
        speakingFallbackTimerRef.current = setTimeout(() => {
          if (turnPhaseRef.current === 'speaking') {
            finishTurn();
          }
        }, 4500);
      } else {
        clearSpeakingFallback();
        finishTurn();
      }
      fetchStatus();
    } catch (err: any) {
      const { result, openUrl, triggerCamera } = await runWebCommanderFallback(cmd);
      handleCommandOutcome(result);
      if (triggerCamera) {
        cameraInputRef.current?.click();
      } else if (openUrl && typeof window !== 'undefined') {
        if (openUrl.startsWith('intent:') || openUrl.startsWith('tel:') || openUrl.startsWith('sms:') || openUrl.startsWith('mailto:')) {
          window.location.href = openUrl;
        } else {
          window.open(openUrl, '_blank', 'noopener,noreferrer');
        }
      }
      finishTurn();
    } finally {
      setIsSubmitting(false);
    }
  };

  const handleEmergencyStop = async () => {
    clearSpeakingFallback();
    await ApiService.emergencyStop().catch(() => {});
    setIsLiveMuted(true);
    setTurnPhase('idle');
    setInterimTranscript('');
    setLiveVoiceState('STOPPED');
    setPipelineStage('IDLE');
    fetchStatus();
    pushToast('Emergency stop activated', 'error');
  };

  const handleResetEmergency = async () => {
    await ApiService.resetEmergency().catch(() => {});
    setIsLiveMuted(false);
    setTurnPhase('idle');
    setLiveVoiceState('IDLE');
    fetchStatus();
    pushToast('Assistant resumed', 'success');
  };

  const handleClearSession = async () => {
    await ApiService.clearSession().catch(() => {});
    setEntries([]);
    setLiveTranscript('');
    setInterimTranscript('');
    fetchStatus();
    pushToast('Session RAM cleared', 'info');
  };

  const handleSaveWakePhrase = async () => {
    const trimmed = wakePhraseInput.trim();
    if (!trimmed) return;
    await ApiService.updateSettings({ wake_phrase: trimmed }).catch(() => {});
    fetchStatus();
    pushToast(`Wake phrase updated to "${trimmed}"`, 'success');
  };

  const handleDeviceChange = async (e: React.ChangeEvent<HTMLSelectElement>) => {
    const idx = e.target.value === '' ? null : parseInt(e.target.value, 10);
    setSelectedDevice(idx);
    await ApiService.selectMicDevice(idx).catch(() => {});
    pushToast('Microphone switched', 'info');
  };

  const handleToggleTts = async () => {
    const next = !ttsEnabled;
    setTtsEnabled(next);
    await ApiService.updateSettings({ tts_enabled: next }).catch(() => {});
    if (!next) {
      await ApiService.stopSpeaking().catch(() => {});
    }
    pushToast(next ? 'Spoken replies enabled' : 'Action-only mode (no speech)', 'info');
  };

  const handleSpeechLangChange = (e: React.ChangeEvent<HTMLSelectElement>) => {
    const val = e.target.value;
    setSpeechLang(val);
    try {
      localStorage.setItem('vc_speech_lang', val);
    } catch {}
    pushToast(`Speech language: ${val === 'auto' ? `Auto (${resolveSpeechLang('auto')})` : val}`, 'info');
  };

  const handleSaveBackendUrl = async () => {
    const trimmed = backendUrlInput.trim();
    if (!trimmed) return;
    if (!/^https?:\/\//i.test(trimmed)) {
      pushToast('URL must start with http:// or https://', 'warning');
      return;
    }
    const saved = setBackendUrl(trimmed);
    setBackendUrlInput(saved);
    const ok = await testBackendConnection(saved);
    setIsConnected(ok);
    if (ok) {
      fetchStatus();
      pushToast('Connected to PC backend', 'success');
    } else {
      pushToast('Saved, but backend unreachable right now (Web Mode active)', 'warning');
    }
  };

  const handleResetBackendUrl = async () => {
    const def = clearBackendUrl();
    setBackendUrlInput(def);
    const ok = await testBackendConnection(def);
    setIsConnected(ok);
    if (ok) fetchStatus();
    pushToast('Backend URL reset to default', 'info');
  };

  const handleCopyPairLink = async () => {
    const target = backendUrlInput.trim().replace(/\/+$/, '');
    if (!target || /127\.0\.0\.1|localhost/i.test(target)) {
      pushToast('Enter your HTTPS tunnel or LAN URL first to pair your phone', 'warning');
      return;
    }
    const pairUrl = `${window.location.origin}/?backend=${encodeURIComponent(target)}`;
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(pairUrl);
      } else {
        const ta = document.createElement('textarea');
        ta.value = pairUrl;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        document.body.removeChild(ta);
      }
      pushToast('Mobile pairing link copied!', 'success');
    } catch {
      pushToast(`Open ${pairUrl} on your phone`, 'info');
    }
  };

  const handleCopyMobileUrl = async () => {
    if (!networkInfo?.mobile_url) return;
    const url = networkInfo.mobile_url;
    try {
      if (navigator.clipboard && window.isSecureContext) {
        await navigator.clipboard.writeText(url);
      } else {
        const ta = document.createElement('textarea');
        ta.value = url;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        document.body.removeChild(ta);
      }
      pushToast('Mobile URL copied', 'success');
    } catch {
      pushToast(`Open ${url} on your phone`, 'info');
    }
  };

  const handleTogglePinMode = async () => {
    if (pipWinInstance) {
      try { pipWinInstance.close(); } catch {}
      setPipWinInstance(null);
      return;
    }

    if ('documentPictureInPicture' in window) {
      try {
        const pipWin = await (window as any).documentPictureInPicture.requestWindow({
          width: 340,
          height: 280,
        });
        [...document.styleSheets].forEach((styleSheet) => {
          try {
            const cssRules = [...styleSheet.cssRules].map((rule) => rule.cssText).join('');
            const style = document.createElement('style');
            style.textContent = cssRules;
            pipWin.document.head.appendChild(style);
          } catch {
            if (styleSheet.href) {
              const link = document.createElement('link');
              link.rel = 'stylesheet';
              link.href = styleSheet.href;
              pipWin.document.head.appendChild(link);
            }
          }
        });
        pipWin.document.body.style.margin = '0';
        pipWin.document.body.style.overflow = 'hidden';
        pipWin.document.body.style.background = '#05070d';
        pipWin.addEventListener('pagehide', () => setPipWinInstance(null));
        setPipWinInstance(pipWin);
      } catch {
        pushToast('PiP unavailable in this browser window', 'warning');
      }
    } else {
      pushToast('Document PiP requires Chrome or Edge', 'info');
    }
  };

  const effectiveVoiceState = status?.is_emergency_stopped
    ? 'STOPPED'
    : status?.is_paused
    ? 'PAUSED'
    : engineMode === 'live'
    ? liveVoiceState
    : liveVoiceState;
  const effectiveMuted = isLiveMuted || (engineMode === 'whisper' && (status?.is_muted ?? false));
  const themeKey =
    effectiveVoiceState === 'STOPPED'
      ? 'STOPPED'
      : effectiveMuted && turnPhase !== 'speaking'
      ? 'MUTED'
      : effectiveVoiceState;
  const theme = ASTRA_THEMES[themeKey] || ASTRA_THEMES.IDLE;
  const isLiveActive = engineMode === 'live' ? liveSpeech.isListening : !effectiveMuted;

  return (
    <div
      className="astra-app"
      style={{
        '--ambient-c1': theme.color,
        '--ambient-c2': theme.secondary,
        '--ambient-c3': theme.tertiary,
      } as React.CSSProperties}
    >
      {/* Animated aurora transmission backdrop */}
      <div className="aurora-backdrop" aria-hidden="true">
        <span className="aurora-blob aurora-b1" />
        <span className="aurora-blob aurora-b2" />
        <span className="aurora-blob aurora-b3" />
      </div>

      {/* Top Glass Header */}
      <header className="astra-header">
        <div className="astra-brand">
          <span
            className="astra-brand-orb"
            style={{ background: `linear-gradient(135deg, ${theme.color}, ${theme.secondary})` }}
          />
          <div className="astra-brand-copy">
            <div className="astra-brand-name">AI Voice Commander</div>
            <div className="astra-brand-meta">
              <span className={`conn-dot ${isConnected ? 'conn-online' : 'conn-offline'}`} />
              <span>{isConnected ? (engineMode === 'live' ? 'Astra Live' : 'Whisper') : 'Web Mode'}</span>
              <span className="hide-xs">
                <span className="meta-sep"> · </span>
                <span>{isConnected ? (modelInfo.hasKey ? 'Hybrid AI' : 'PC Ready') : 'No PC Linked'}</span>
              </span>
            </div>
          </div>
        </div>

        <nav className="astra-header-nav" aria-label="Workspace controls">
          <button
            type="button"
            className={`pill-btn nav-icon-btn ${activeDrawer === 'vision' ? 'pill-btn-active' : ''}`}
            onClick={() => setActiveDrawer((d) => (d === 'vision' ? 'none' : 'vision'))}
            aria-label="Vision"
            title="Desktop Vision"
          >
            <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <path d="M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12Z" />
              <circle cx="12" cy="12" r="3" />
            </svg>
            <span className="nav-btn-label">Vision</span>
          </button>
          <button
            type="button"
            className={`pill-btn nav-icon-btn ${activeDrawer === 'settings' ? 'pill-btn-active' : ''}`}
            onClick={() => setActiveDrawer((d) => (d === 'settings' ? 'none' : 'settings'))}
            aria-label="Settings"
            title="Settings"
          >
            <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
              <circle cx="12" cy="12" r="3" />
              <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09a1.65 1.65 0 0 0-1-1.51 1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09a1.65 1.65 0 0 0 1.51-1 1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c0 .66.39 1.26 1 1.51.3.12.63.18.96.18H21a2 2 0 1 1 0 4h-.09c-.66 0-1.26.39-1.51 1Z" />
            </svg>
            <span className="nav-btn-label">Settings</span>
          </button>
          <button
            type="button"
            className={`pill-btn hide-mobile ${pipWinInstance ? 'pill-btn-active' : ''}`}
            onClick={handleTogglePinMode}
          >
            {pipWinInstance ? 'Unpin' : 'Pin PiP'}
          </button>
          {status?.is_emergency_stopped ? (
            <button type="button" className="pill-btn pill-btn-amber nav-icon-btn" onClick={handleResetEmergency} aria-label="Reset Stop">
              <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <path d="M3 12a9 9 0 1 0 3-6.7L3 8" />
                <path d="M3 3v5h5" />
              </svg>
              <span className="nav-btn-label">Reset</span>
            </button>
          ) : (
            <button type="button" className="pill-btn pill-btn-stop nav-icon-btn" onClick={handleEmergencyStop} aria-label="Emergency Stop" title="Emergency Stop">
              <svg width="13" height="13" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
                <rect x="4" y="4" width="16" height="16" rx="3" />
              </svg>
              <span className="nav-btn-label">Stop</span>
            </button>
          )}
        </nav>
      </header>

      {/* Main Locked-Viewport Shell (Orb & Omnibar ALWAYS visible!) */}
      <div className={`astra-shell ${activeDrawer !== 'none' ? 'astra-shell-drawer' : ''}`}>
        <main className="astra-center-stage">
          {/* Hero Orb Section */}
          <section className={`astra-hero ${entries.length > 0 ? 'astra-hero-compact' : ''}`}>
            <AstraOrb
              voiceState={effectiveVoiceState}
              levelDbfs={liveLevelDbfs}
              isMuted={effectiveMuted && turnPhase !== 'speaking'}
              isLiveActive={isLiveActive}
              onClick={handleOrbClick}
              size="lg"
            />

            <div className="astra-status-readout">
              <div className="astra-state-title" style={{ color: theme.color }}>
                {theme.label}
              </div>
              <div className="astra-live-caption">
                {interimTranscript ? (
                  <span className="caption-interim">{interimTranscript}</span>
                ) : (
                  <span className="caption-muted">
                    {turnPhase === 'idle' && engineMode === 'live' && turnMode === 'tap'
                      ? (isMobile ? 'Tap orb or mic to speak' : 'Tap orb or press SPACE to speak (auto-cuts when you pause)')
                      : turnPhase === 'listening' && turnMode === 'wake'
                      ? `Waiting for "${status?.wake_phrase || 'Hey Commander'}"...`
                      : theme.hint}
                  </span>
                )}
              </div>
            </div>

            <TransmissionStrip
              stage={pipelineStage}
              voiceState={effectiveVoiceState}
              detail={pipelineDetail}
            />

            {/* Voice Control Pill Bar */}
            <div className="voice-pill-bar">
              {liveSpeech.isSupported && isConnected && (
                <div className="segmented-toggle" role="group" aria-label="Voice engine mode">
                  <button
                    type="button"
                    className={`seg-btn ${engineMode === 'live' ? 'seg-active' : ''}`}
                    onClick={() => {
                      setEngineMode('live');
                      setTurnPhase('idle');
                      setLiveVoiceState('IDLE');
                      pushToast('Astra Live mode enabled', 'info');
                    }}
                  >
                    Astra Live
                  </button>
                  <button
                    type="button"
                    className={`seg-btn ${engineMode === 'whisper' ? 'seg-active' : ''}`}
                    onClick={() => {
                      setEngineMode('whisper');
                      setTurnPhase('idle');
                      pushToast('Offline Local Whisper enabled', 'info');
                    }}
                  >
                    Whisper
                  </button>
                </div>
              )}

              {engineMode === 'live' && (
                <div className="segmented-toggle" role="group" aria-label="Turn mode">
                  <button
                    type="button"
                    className={`seg-btn ${turnMode === 'tap' ? 'seg-active' : ''}`}
                    onClick={() => selectTurnMode('tap')}
                    title="One turn per tap/SPACE; auto-cuts on pause and stops cleanly"
                  >
                    Tap to Talk
                  </button>
                  <button
                    type="button"
                    className={`seg-btn ${turnMode === 'auto' ? 'seg-active' : ''}`}
                    onClick={() => selectTurnMode('auto')}
                    title="Full ChatGPT Astra loop: listen -> cut -> answer -> listen again"
                  >
                    Auto Turn
                  </button>
                  <button
                    type="button"
                    className={`seg-btn ${turnMode === 'wake' ? 'seg-active' : ''}`}
                    onClick={() => selectTurnMode('wake')}
                    title="Ignores room chatter unless wake word is spoken"
                  >
                    Wake Word
                  </button>
                </div>
              )}

              {engineMode === 'whisper' && (
                <button
                  type="button"
                  className={`pill-btn ${isPttPressed ? 'pill-btn-ptt' : 'pill-btn-active'}`}
                  onPointerDown={(e) => {
                    e.currentTarget.setPointerCapture?.(e.pointerId);
                    setIsPttPressed(true);
                    ApiService.setPushToTalk(true).catch(() => {});
                  }}
                  onPointerUp={() => {
                    setIsPttPressed(false);
                    ApiService.setPushToTalk(false).catch(() => {});
                  }}
                  onPointerCancel={() => {
                    setIsPttPressed(false);
                    ApiService.setPushToTalk(false).catch(() => {});
                  }}
                >
                  {isPttPressed ? 'Transmitting...' : 'Hold to Talk'}
                </button>
              )}

              {turnPhase === 'speaking' ? (
                <button
                  type="button"
                  className="pill-btn pill-btn-amber"
                  onClick={handleOrbClick}
                >
                  Interrupt
                </button>
              ) : turnPhase === 'listening' && engineMode === 'live' ? (
                <button
                  type="button"
                  className="pill-btn pill-btn-active"
                  onClick={handleOrbClick}
                >
                  {interimTranscript ? 'Send Now' : 'Stop Listening'}
                </button>
              ) : (
                <button
                  type="button"
                  className={`pill-btn ${effectiveMuted ? 'pill-btn-danger' : ''}`}
                  onClick={handleToggleMute}
                >
                  {effectiveMuted ? 'Unmute Mic' : 'Mute Mic'}
                </button>
              )}
            </div>
          </section>

          {/* Scrollable Conversation & Verified Execution Stream */}
          <ConversationStream entries={entries} interimTranscript={interimTranscript} />

          {isInsecureLan && (
            <div className="mobile-notice-pill" role="note">
              Mobile HTTP mode: typing, touch controls, Vision, and Settings work here. Phone microphone requires HTTPS or localhost.
            </div>
          )}

          {/* Always-Visible Pinned Bottom Omnibar */}
          <form onSubmit={handleTextSubmit} className="astra-omnibar">
            <button
              type="button"
              className={`omnibar-mic-btn ${turnPhase === 'listening' ? 'omnibar-mic-active' : ''} ${effectiveMuted ? 'omnibar-mic-muted' : ''}`}
              onClick={handleOrbClick}
              aria-label={turnPhase === 'listening' ? 'Stop or send voice' : 'Tap to talk'}
              title={turnPhase === 'listening' ? 'Tap to send/stop' : 'Tap to speak'}
              style={
                turnPhase === 'listening'
                  ? { background: `linear-gradient(135deg, ${theme.color}, ${theme.secondary})` }
                  : undefined
              }
            >
              <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <rect x="9" y="3" width="6" height="12" rx="3" />
                <path d="M5 11a7 7 0 0 0 14 0" />
                <line x1="12" y1="18" x2="12" y2="21" />
              </svg>
            </button>
            <input
              type="text"
              className="omnibar-input"
              placeholder={
                engineMode === 'live'
                  ? 'Type or tap mic to speak...'
                  : 'Hold mic or type command...'
              }
              value={commandInput}
              onChange={(e) => setCommandInput(e.target.value)}
              disabled={isSubmitting}
              aria-label="Command input"
            />
            {entries.length > 0 && !commandInput.trim() && (
              <button
                type="button"
                className="omnibar-ghost-btn"
                onClick={handleClearSession}
                title="Clear conversation from RAM"
              >
                Clear
              </button>
            )}
            <button
              type="submit"
              className="omnibar-send-btn"
              disabled={isSubmitting || !commandInput.trim()}
              aria-label="Send command"
              style={{
                background: commandInput.trim()
                  ? `linear-gradient(135deg, ${theme.color}, ${theme.secondary})`
                  : undefined,
              }}
            >
              {isSubmitting ? (
                <span className="send-spinner" />
              ) : (
                <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.4" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                  <line x1="22" y1="2" x2="11" y2="13" />
                  <polygon points="22 2 15 22 11 13 2 9 22 2" />
                </svg>
              )}
            </button>
          </form>
        </main>

        {/* Mobile dimmed backdrop behind bottom sheet */}
        {activeDrawer !== 'none' && (
          <div
            className="drawer-backdrop"
            onClick={() => setActiveDrawer('none')}
            aria-hidden="true"
          />
        )}

        {/* Right Slide-in / Mobile Bottom-Sheet Utility Drawer */}
        {activeDrawer !== 'none' && (
          <aside className="astra-drawer" aria-label={activeDrawer === 'vision' ? 'Desktop vision' : 'Settings'}>
            <div className="drawer-handle" aria-hidden="true" />
            <div className="drawer-header-tabs">
              <button
                type="button"
                className={`drawer-tab ${activeDrawer === 'vision' ? 'drawer-tab-active' : ''}`}
                onClick={() => setActiveDrawer('vision')}
              >
                Vision
              </button>
              <button
                type="button"
                className={`drawer-tab ${activeDrawer === 'settings' ? 'drawer-tab-active' : ''}`}
                onClick={() => setActiveDrawer('settings')}
              >
                Settings
              </button>
              <button
                type="button"
                className="drawer-close"
                onClick={() => setActiveDrawer('none')}
                aria-label="Close panel"
              >
                ×
              </button>
            </div>

            <div className="drawer-content">
              {activeDrawer === 'vision' ? (
                <ScreenPreview active={activeDrawer === 'vision'} isConnected={isConnected} />
              ) : (
                <div className="settings-stack">
                  <div className="drawer-section">
                    <span className="drawer-title">PC Backend Connection</span>
                    <div className="settings-row">
                      <input
                        type="url"
                        className="glass-input"
                        value={backendUrlInput}
                        onChange={(e) => setBackendUrlInput(e.target.value)}
                        placeholder="https://xxxx.trycloudflare.com"
                        aria-label="PC backend URL"
                      />
                      <button type="button" className="pill-btn pill-btn-active" onClick={handleSaveBackendUrl}>
                        Connect
                      </button>
                    </div>
                    <div className="settings-row-wrap">
                      <button type="button" className="pill-btn" onClick={handleCopyPairLink}>
                        Copy Phone Pair Link
                      </button>
                      <button type="button" className="pill-btn" onClick={handleResetBackendUrl}>
                        Reset
                      </button>
                    </div>
                    <p className="settings-hint">
                      {isConnected
                        ? 'Connected to your Windows PC — local apps, clicks, OCR, and voice control are active.'
                        : 'Web Mode active (opens websites & searches directly on phone/desktop). Connect your PC backend URL above to launch local Windows apps.'}
                    </p>
                  </div>

                  <div className="drawer-section">
                    <span className="drawer-title">Agent State</span>
                    <div className="settings-grid">
                      <div className="mini-stat">
                        <span className="mini-stat-label">State</span>
                        <span className={`badge badge-${(status?.state || 'idle').toLowerCase()}`}>
                          {status?.state || 'OFFLINE'}
                        </span>
                      </div>
                      <div className="mini-stat">
                        <span className="mini-stat-label">Session Turns</span>
                        <strong className="mini-stat-val">{status?.session?.turn_count || 0} / 5</strong>
                      </div>
                      <div className="mini-stat">
                        <span className="mini-stat-label">Audio Level</span>
                        <strong className="mini-stat-val">
                          {effectiveMuted ? 'Muted' : `${liveLevelDbfs.toFixed(0)} dBFS`}
                        </strong>
                      </div>
                      <div className="mini-stat">
                        <span className="mini-stat-label">Whisper Model</span>
                        <strong className="mini-stat-val">{modelInfo.model || 'tiny.en'}</strong>
                      </div>
                    </div>
                  </div>

                  <div className="drawer-section">
                    <span className="drawer-title">Voice Response Mode</span>
                    <div className="settings-row">
                      <button
                        type="button"
                        className={`pill-btn ${!ttsEnabled ? 'pill-btn-active' : ''}`}
                        onClick={() => { if (ttsEnabled) handleToggleTts(); }}
                      >
                        Action Only (Silent)
                      </button>
                      <button
                        type="button"
                        className={`pill-btn ${ttsEnabled ? 'pill-btn-active' : ''}`}
                        onClick={() => { if (!ttsEnabled) handleToggleTts(); }}
                      >
                        Speak Replies
                      </button>
                    </div>
                    <p className="settings-hint">
                      Action-Only stops the app from speaking back so it executes silently without hearing its own voice.
                    </p>
                  </div>

                  <div className="drawer-section">
                    <span className="drawer-title">Speech Recognition Language</span>
                    <select
                      value={speechLang}
                      onChange={handleSpeechLangChange}
                      className="glass-select glass-select-full"
                      aria-label="Speech recognition language"
                    >
                      <option value="auto">Auto ({resolveSpeechLang('auto')})</option>
                      <option value="en-IN">English (India) — en-IN</option>
                      <option value="en-US">English (US) — en-US</option>
                      <option value="en-GB">English (UK) — en-GB</option>
                    </select>
                    <p className="settings-hint">
                      Using <code>en-IN</code> improves accuracy for Indian English accents, YouTube, Flipkart, and local apps.
                    </p>
                  </div>

                  {networkInfo && (
                    <div className="drawer-section">
                      <span className="drawer-title">Mobile Access (Same Wi-Fi)</span>
                      <div className="mobile-url-box">
                        <code className="mobile-url-text">{networkInfo.mobile_url}</code>
                        <button
                          type="button"
                          className="pill-btn pill-btn-active"
                          onClick={handleCopyMobileUrl}
                        >
                          Copy
                        </button>
                      </div>
                      <p className="settings-hint">
                        {networkInfo.lan_enabled
                          ? 'Open this URL on your phone browser. Text commands, Vision, and Settings work over HTTP; phone microphone requires HTTPS.'
                          : 'Server is bound locally (127.0.0.1). Restart with run_operator.bat to enable LAN access.'}
                      </p>
                    </div>
                  )}

                  <div className="drawer-section">
                    <span className="drawer-title">Wake Phrase</span>
                    <div className="settings-row">
                      <input
                        type="text"
                        className="glass-input"
                        value={wakePhraseInput}
                        onChange={(e) => setWakePhraseInput(e.target.value)}
                        placeholder="e.g. Hey Commander"
                      />
                      <button type="button" className="pill-btn pill-btn-active" onClick={handleSaveWakePhrase}>
                        Save
                      </button>
                    </div>
                  </div>

                  <div className="drawer-section">
                    <span className="drawer-title">Microphone Input</span>
                    <select
                      value={selectedDevice ?? ''}
                      onChange={handleDeviceChange}
                      className="glass-select glass-select-full"
                    >
                      <option value="">System Default Microphone</option>
                      {devices.map((d) => (
                        <option key={d.index} value={d.index}>
                          {d.name}
                        </option>
                      ))}
                    </select>
                  </div>

                  <div className="drawer-section">
                    <span className="drawer-title">Runtime Controls</span>
                    <div className="settings-row-wrap">
                      {status?.is_paused ? (
                        <button
                          type="button"
                          className="pill-btn pill-btn-active"
                          onClick={async () => {
                            await ApiService.resume();
                            fetchStatus();
                          }}
                        >
                          Resume
                        </button>
                      ) : (
                        <button
                          type="button"
                          className="pill-btn"
                          onClick={async () => {
                            await ApiService.pause();
                            fetchStatus();
                          }}
                        >
                          Pause
                        </button>
                      )}
                      <button
                        type="button"
                        className="pill-btn"
                        onClick={async () => {
                          await ApiService.cancel();
                          fetchStatus();
                          pushToast('Cancelled current action', 'info');
                        }}
                      >
                        Cancel Task
                      </button>
                      <button type="button" className="pill-btn pill-btn-danger" onClick={handleClearSession}>
                        Purge RAM
                      </button>
                    </div>
                  </div>
                </div>
              )}
            </div>
          </aside>
        )}
      </div>

      {/* Hidden native camera input triggered by "open camera" on phones */}
      <input
        ref={cameraInputRef}
        type="file"
        accept="image/*"
        capture="environment"
        style={{ display: 'none' }}
        aria-hidden="true"
      />

      {/* Toast Notifications */}
      {toasts.length > 0 && (
        <div className="toast-stack" role="status" aria-live="polite">
          {toasts.map((t) => (
            <div key={t.id} className={`toast-item toast-${t.kind}`}>
              {t.message}
            </div>
          ))}
        </div>
      )}

      {/* Minimal Floating Mini Orb Dock */}
      {!pipWinInstance && (
        <FloatingHUD
          liveLevelDbfs={liveLevelDbfs}
          liveVoiceState={effectiveVoiceState}
          liveTranscript={interimTranscript || liveTranscript}
          isMuted={effectiveMuted}
          isLiveActive={isLiveActive}
          isPipActive={!!pipWinInstance}
          onTogglePip={handleTogglePinMode}
          onOrbClick={handleOrbClick}
          onToggleMute={handleToggleMute}
          onEmergencyStop={handleEmergencyStop}
        />
      )}

      {/* Always-on-top Document PiP Window */}
      {pipWinInstance &&
        createPortal(
          <PipWidget
            liveLevelDbfs={liveLevelDbfs}
            liveVoiceState={effectiveVoiceState}
            liveTranscript={interimTranscript || liveTranscript}
            isMuted={effectiveMuted}
            isLiveActive={isLiveActive}
            onOrbClick={handleOrbClick}
            onToggleMute={handleToggleMute}
            onEmergencyStop={handleEmergencyStop}
            onClose={() => {
              try { pipWinInstance.close(); } catch {}
              setPipWinInstance(null);
            }}
          />,
          pipWinInstance.document.body,
        )}

      {/* High-risk Approval Modal */}
      {pendingApproval && (
        <ApprovalDialog
          token={pendingApproval}
          onDecision={(approved) => {
            setPendingApproval(null);
            fetchStatus();
            pushToast(approved ? 'Approved action executed' : 'Action rejected', approved ? 'success' : 'warning');
          }}
        />
      )}
    </div>
  );
};

export default App;
