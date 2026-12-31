import { useCallback, useEffect, useRef, useState } from 'react';

interface SpeechRecognitionAlternative {
  transcript: string;
  confidence: number;
}

interface SpeechRecognitionResult {
  readonly isFinal: boolean;
  readonly length: number;
  [index: number]: SpeechRecognitionAlternative;
}

interface SpeechRecognitionResultList {
  readonly length: number;
  [index: number]: SpeechRecognitionResult;
}

interface SpeechRecognitionEvent extends Event {
  readonly resultIndex: number;
  readonly results: SpeechRecognitionResultList;
}

interface SpeechRecognitionErrorEvent extends Event {
  readonly error: string;
  readonly message: string;
}

interface BrowserSpeechRecognition extends EventTarget {
  continuous: boolean;
  interimResults: boolean;
  lang: string;
  maxAlternatives: number;
  start(): void;
  stop(): void;
  abort(): void;
  onstart: ((ev: Event) => void) | null;
  onresult: ((ev: SpeechRecognitionEvent) => void) | null;
  onerror: ((ev: SpeechRecognitionErrorEvent) => void) | null;
  onend: ((ev: Event) => void) | null;
}

type SpeechRecognitionCtor = new () => BrowserSpeechRecognition;

function getSpeechRecognitionCtor(): SpeechRecognitionCtor | null {
  if (typeof window === 'undefined') return null;
  const w = window as any;
  return w.SpeechRecognition || w.webkitSpeechRecognition || null;
}

/**
 * Resolves the best default recognition locale for the user's device.
 * Automatically picks `en-IN` for India timezone (`Asia/Kolkata` / `Asia/Calcutta`)
 * so Indian English app/site names and accents transcribe much more accurately.
 */
export function resolveSpeechLang(preferred?: string): string {
  if (preferred && preferred !== 'auto') return preferred;
  try {
    const tz = Intl.DateTimeFormat().resolvedOptions().timeZone || '';
    if (tz.includes('Kolkata') || tz.includes('Calcutta')) return 'en-IN';
  } catch {}
  if (typeof navigator !== 'undefined' && navigator.language) {
    return navigator.language;
  }
  return 'en-US';
}

const COMMAND_HINT_RE =
  /\b(open|launch|search|find|play|login|log in|youtube|flipkart|amazon|instagram|whatsapp|chrome|edge|notepad|calculator|vizedraw|close|minimize|maximize|scroll|click|type|volume|mute|pause|resume|new tab)\b/i;

/** Normalizes common Web Speech split/spacing glitches. */
export function normalizeTranscript(raw: string): string {
  return raw
    .replace(/\byou\s+tube\b/gi, 'YouTube')
    .replace(/\bflip\s+kart\b/gi, 'Flipkart')
    .replace(/\bnote\s+pad\b/gi, 'Notepad')
    .replace(/\bwhats\s+app\b/gi, 'WhatsApp')
    .replace(/\binsta\s+gram\b/gi, 'Instagram')
    .replace(/\bvise\s*draw\b/gi, 'vizeDraw')
    .replace(/\bwise\s+draw\b/gi, 'vizeDraw')
    .replace(/\s+/g, ' ')
    .trim();
}

/** Picks the clearest alternative from maxAlternatives=3, favoring command/app words when close. */
function pickBestAlternative(result: SpeechRecognitionResult): string {
  if (!result || result.length === 0) return '';
  let best = result[0].transcript || '';
  let bestScore = (result[0].confidence || 0.7) + (COMMAND_HINT_RE.test(best) ? 0.14 : 0);

  for (let j = 1; j < result.length; j++) {
    const alt = result[j];
    const t = alt?.transcript || '';
    if (!t) continue;
    const score = (alt.confidence || 0.5) + (COMMAND_HINT_RE.test(t) ? 0.14 : 0);
    if (score > bestScore) {
      bestScore = score;
      best = t;
    }
  }
  return normalizeTranscript(best);
}

interface UseLiveSpeechOptions {
  /** Whether the mic should actively capture the current single turn right now. */
  active: boolean;
  /** Preferred BCP-47 speech locale ('auto' | 'en-IN' | 'en-US' | 'en-GB'). */
  lang?: string;
  /** Wake phrase filter (only applied when requireWakeWord is true). */
  wakePhrase: string;
  requireWakeWord: boolean;
  /** Milliseconds of silence after last heard word before cutting off & sending the turn. */
  silenceCutMs?: number;
  /** Hard cap per turn so constant TV/room noise cannot trap the mic open. */
  maxTurnMs?: number;
  onTurnComplete: (transcript: string) => void;
  onInterimTranscript: (transcript: string) => void;
  onTurnTimeout?: () => void;
  onError?: (error: string) => void;
}

/**
 * Single-turn ChatGPT Astra / Hey Google style streaming speech recognition hook.
 *
 * Improvements for clarity & mobile reliability:
 * - Auto-detects `en-IN` / browser locale (or user-selected language in Settings).
 * - Uses `maxAlternatives = 3` and prefers recognized command/app vocabulary.
 * - Normalizes split site/app names ("you tube" -> "YouTube", "flip kart" -> "Flipkart").
 * - Cuts cleanly after `1350ms` mid-sentence silence or `650ms` after a finalized phrase.
 */
export function useLiveSpeech({
  active,
  lang = 'auto',
  wakePhrase,
  requireWakeWord,
  silenceCutMs = 1350,
  maxTurnMs = 12000,
  onTurnComplete,
  onInterimTranscript,
  onTurnTimeout,
  onError,
}: UseLiveSpeechOptions) {
  const isSupported = Boolean(getSpeechRecognitionCtor());
  const [isListening, setIsListening] = useState(false);
  const [liveError, setLiveError] = useState<string | null>(null);

  const recRef = useRef<BrowserSpeechRecognition | null>(null);
  const silenceTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const maxTurnTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const committedRef = useRef(false);
  const finalChunksRef = useRef('');
  const latestInterimRef = useRef('');

  const callbacksRef = useRef({
    onTurnComplete,
    onInterimTranscript,
    onTurnTimeout,
    onError,
    wakePhrase,
    requireWakeWord,
    silenceCutMs,
    maxTurnMs,
  });

  useEffect(() => {
    callbacksRef.current = {
      onTurnComplete,
      onInterimTranscript,
      onTurnTimeout,
      onError,
      wakePhrase,
      requireWakeWord,
      silenceCutMs,
      maxTurnMs,
    };
  }, [onTurnComplete, onInterimTranscript, onTurnTimeout, onError, wakePhrase, requireWakeWord, silenceCutMs, maxTurnMs]);

  const clearTimers = useCallback(() => {
    if (silenceTimerRef.current) {
      clearTimeout(silenceTimerRef.current);
      silenceTimerRef.current = null;
    }
    if (maxTurnTimerRef.current) {
      clearTimeout(maxTurnTimerRef.current);
      maxTurnTimerRef.current = null;
    }
  }, []);

  const stopRecognition = useCallback(() => {
    clearTimers();
    if (recRef.current) {
      try {
        recRef.current.onresult = null;
        recRef.current.onerror = null;
        recRef.current.onend = null;
        recRef.current.abort();
      } catch {}
      recRef.current = null;
    }
    setIsListening(false);
  }, [clearTimers]);

  const commitTurn = useCallback((rawText: string) => {
    if (committedRef.current) return;
    const text = normalizeTranscript(rawText);
    clearTimers();

    if (!text) {
      return;
    }

    const { requireWakeWord: needWake, wakePhrase: wp } = callbacksRef.current;
    if (needWake && wp.trim()) {
      const lower = text.toLowerCase();
      const lowerWp = wp.toLowerCase().trim();
      if (!lower.includes(lowerWp) && !lower.includes('commander')) {
        // Ignore room chatter without wake word — reset buffers and keep listening
        finalChunksRef.current = '';
        latestInterimRef.current = '';
        callbacksRef.current.onInterimTranscript('');
        return;
      }
    }

    committedRef.current = true;
    finalChunksRef.current = '';
    latestInterimRef.current = '';
    callbacksRef.current.onInterimTranscript('');
    stopRecognition();
    callbacksRef.current.onTurnComplete(text);
  }, [clearTimers, stopRecognition]);

  const forceCommitNow = useCallback(() => {
    const combined = `${finalChunksRef.current} ${latestInterimRef.current}`.trim();
    if (combined) {
      commitTurn(combined);
    } else {
      stopRecognition();
      callbacksRef.current.onTurnTimeout?.();
    }
  }, [commitTurn, stopRecognition]);

  useEffect(() => {
    const Ctor = getSpeechRecognitionCtor();
    if (!Ctor || !active) {
      stopRecognition();
      return;
    }

    committedRef.current = false;
    finalChunksRef.current = '';
    latestInterimRef.current = '';
    let cancelled = false;
    let retries = 0;
    let retryTimer: ReturnType<typeof setTimeout> | null = null;
    const resolvedLang = resolveSpeechLang(lang);

    const scheduleRestart = (delayMs: number) => {
      if (cancelled || committedRef.current) return;
      if (retryTimer) clearTimeout(retryTimer);
      retryTimer = setTimeout(() => {
        if (!cancelled && !committedRef.current) {
          if (typeof document !== 'undefined' && document.hidden) {
            return; // visibilitychange will re-trigger when tab returns to foreground
          }
          startTurn();
        }
      }, delayMs);
    };

    const startTurn = () => {
      if (cancelled || committedRef.current) return;
      if (typeof document !== 'undefined' && document.hidden) return;
      try {
        const rec = new Ctor();
        rec.continuous = true;
        rec.interimResults = true;
        rec.lang = resolvedLang;
        rec.maxAlternatives = 3;

        rec.onstart = () => {
          if (cancelled) return;
          retries = 0;
          setIsListening(true);
          setLiveError(null);
        };

        rec.onresult = (event: SpeechRecognitionEvent) => {
          if (cancelled || committedRef.current) return;

          let interim = '';
          let newFinal = '';

          for (let i = event.resultIndex; i < event.results.length; i++) {
            const res = event.results[i];
            const phrase = res.isFinal ? pickBestAlternative(res) : normalizeTranscript(res[0]?.transcript || '');
            if (res.isFinal) {
              newFinal += phrase + ' ';
            } else {
              interim += phrase;
            }
          }

          if (newFinal) {
            finalChunksRef.current = `${finalChunksRef.current} ${newFinal}`.trim();
          }
          latestInterimRef.current = interim.trim();

          const combined = normalizeTranscript(`${finalChunksRef.current} ${latestInterimRef.current}`);
          if (!combined) return;

          callbacksRef.current.onInterimTranscript(combined);

          // Start max-turn safety timer once speech actually begins
          if (!maxTurnTimerRef.current) {
            maxTurnTimerRef.current = setTimeout(() => {
              if (!cancelled && !committedRef.current) {
                commitTurn(`${finalChunksRef.current} ${latestInterimRef.current}`);
              }
            }, callbacksRef.current.maxTurnMs);
          }

          // Reset silence end-of-turn cut timer on every heard word
          if (silenceTimerRef.current) {
            clearTimeout(silenceTimerRef.current);
          }
          const delay = newFinal && !interim.trim()
            ? Math.min(650, callbacksRef.current.silenceCutMs)
            : callbacksRef.current.silenceCutMs;
          silenceTimerRef.current = setTimeout(() => {
            if (!cancelled && !committedRef.current) {
              commitTurn(`${finalChunksRef.current} ${latestInterimRef.current}`);
            }
          }, delay);
        };

        rec.onerror = (event: SpeechRecognitionErrorEvent) => {
          const err = event.error;
          if (err === 'no-speech' || err === 'aborted') return;
          if (err === 'not-allowed' || err === 'service-not-allowed') {
            setLiveError('Microphone access denied in browser.');
            callbacksRef.current.onError?.('Microphone access denied in browser.');
            stopRecognition();
            return;
          }
          // Transient Android Chrome errors ('audio-capture', 'network') -> retry cleanly
          setLiveError(`Live speech: ${err}`);
          if (retries < 3) {
            retries += 1;
            scheduleRestart(450 * retries);
          }
        };

        rec.onend = () => {
          if (cancelled || committedRef.current) {
            setIsListening(false);
            return;
          }
          const combined = `${finalChunksRef.current} ${latestInterimRef.current}`.trim();
          if (combined) {
            commitTurn(combined);
            return;
          }
          setIsListening(false);
          scheduleRestart(350);
        };

        recRef.current = rec;
        rec.start();
      } catch (err: any) {
        setLiveError(err?.message || 'Speech recognition failed');
        setIsListening(false);
        if (retries < 3) {
          retries += 1;
          scheduleRestart(500 * retries);
        }
      }
    };

    const onVisibility = () => {
      if (!document.hidden && !cancelled && !committedRef.current && !recRef.current) {
        scheduleRestart(350);
      }
    };
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', onVisibility);
    }

    startTurn();

    return () => {
      cancelled = true;
      if (retryTimer) clearTimeout(retryTimer);
      if (typeof document !== 'undefined') {
        document.removeEventListener('visibilitychange', onVisibility);
      }
      stopRecognition();
    };
  }, [active, lang, commitTurn, stopRecognition]);

  return { isSupported, isListening, liveError, forceCommitNow, stop: stopRecognition };
}
