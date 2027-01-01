import { CommandExecutionResult } from '../types';

export interface WebFallbackOutcome {
  result: CommandExecutionResult;
  openUrl?: string;
  triggerCamera?: boolean;
}

export function isMobileBrowser(): boolean {
  if (typeof navigator === 'undefined') return false;
  return /Android|iPhone|iPad|iPod/i.test(navigator.userAgent);
}

function detectPlatform(): 'android' | 'ios' | 'desktop' {
  if (typeof navigator === 'undefined') return 'desktop';
  const ua = navigator.userAgent;
  if (/Android/i.test(ua)) return 'android';
  if (/iPhone|iPad|iPod/i.test(ua)) return 'ios';
  return 'desktop';
}

/**
 * Builds an Android Chrome intent:// URI that opens an INSTALLED app directly
 * WITHOUT hijacking to Google Play Store (omits S.browser_fallback_url).
 */
function buildAndroidAppIntent(pkg?: string, appUri?: string): string | undefined {
  if (appUri && /^[a-z][a-z0-9+.\-]*:\/\//i.test(appUri)) {
    const schemeMatch = appUri.match(/^([a-z][a-z0-9+.\-]*):\/\/(.*)$/i);
    if (schemeMatch) {
      const scheme = schemeMatch[1];
      const rest = schemeMatch[2] || '';
      if (/^https?$/i.test(scheme)) {
        return pkg ? `intent://${rest}#Intent;scheme=${scheme};package=${pkg};end` : appUri;
      }
      return pkg
        ? `intent://${rest}#Intent;scheme=${scheme};package=${pkg};end`
        : appUri;
    }
  }
  if (pkg) {
    // Launch package directly without Play Store redirect
    return `intent://#Intent;package=${pkg};end`;
  }
  return undefined;
}

function makeWebResult(
  intent: string,
  message: string,
  url?: string,
  status: string = 'COMPLETED',
  triggerCamera: boolean = false,
  fallbackWebUrl?: string,
): WebFallbackOutcome {
  return {
    openUrl: url,
    triggerCamera,
    result: {
      status,
      user_intent: intent,
      actions: [
        {
          action: triggerCamera ? 'open_camera' : url ? 'open_url' : 'respond',
          execution_success: status === 'COMPLETED',
          message,
          verification: {
            status: status === 'COMPLETED' ? 'SUCCESS' : 'INCONCLUSIVE',
            message: url ? 'Tap Open App if prompted or blocked' : 'Web Mode',
          },
          url,
          fallback_url: fallbackWebUrl,
        } as any,
      ],
    },
  };
}

/**
 * Dynamic, zero-hardcoded-list Web & Mobile command resolver.
 * 1. Standard device URI schemes (camera capture, tel:, sms:, mailto:, maps, domains, time/date).
 * 2. Vercel serverless /api/resolve (Gemini AI) for ANY app, website, search, or question.
 * 3. Direct Android intent:// launcher WITHOUT Play Store hijacking when opening installed apps.
 */
export async function runWebCommanderFallback(rawCommand: string): Promise<WebFallbackOutcome> {
  const platform = detectPlatform();
  const isMobile = platform !== 'desktop';
  const isAndroid = platform === 'android';

  const trimmed = rawCommand.trim();
  const text = trimmed
    .toLowerCase()
    .replace(/[?!.,;:]+$/g, '')
    .replace(/^(?:(?:hey|ok|okay|please|and|then|now|also|can you|could you)\s+)+/i, '')
    .trim();

  if (!text) {
    return makeWebResult('Empty command', 'Tap the mic and speak a command.');
  }

  // Standard local device clocks
  if (/what(?:'s| is) the time|current time|time now|tell me the time/.test(text)) {
    return makeWebResult('Tell time', `It's ${new Date().toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })}.`);
  }
  if (/what(?:'s| is) (?:the |today'?s )?date|today'?s date|what day is it/.test(text)) {
    return makeWebResult('Tell date', `Today is ${new Date().toLocaleDateString([], { weekday: 'long', month: 'long', day: 'numeric', year: 'numeric' })}.`);
  }

  // Real live device battery via Web Battery Status API (NEVER let AI guess a fake percentage!)
  if (/\b(?:battery|charge|charging)\b/.test(text)) {
    try {
      const nav = navigator as any;
      if (typeof nav.getBattery === 'function') {
        const bat = await nav.getBattery();
        const pct = Math.round((bat.level ?? 0) * 100);
        const state = bat.charging ? 'charging' : 'not charging';
        return makeWebResult('Battery status', `Your battery is at ${pct}% (${state}).`);
      }
    } catch {}
    return makeWebResult(
      'Battery status',
      'Your browser does not expose live battery status to websites. Check the status bar at the top of your screen.',
      undefined,
      'FAILED',
    );
  }

  // Real live network / device memory / CPU info from browser APIs (never hallucinated!)
  if (/\b(?:ram|memory|cpu|cores|network|internet|connection|wifi|signal)\b/.test(text) && /\b(?:what|how|check|status|my|show|info|usage|speed)\b/.test(text)) {
    const nav = navigator as any;
    const parts: string[] = [];
    parts.push(navigator.onLine ? 'Online' : 'Offline');
    if (nav.connection?.effectiveType) parts.push(`Connection: ${String(nav.connection.effectiveType).toUpperCase()}`);
    if (typeof nav.deviceMemory === 'number') parts.push(`Approx. RAM: ${nav.deviceMemory} GB`);
    if (typeof nav.hardwareConcurrency === 'number') parts.push(`CPU cores: ${nav.hardwareConcurrency}`);
    return makeWebResult('Device status', `${parts.join(' · ')}. (Browsers don't expose live free RAM or disk usage.)`);
  }

  // Standard OS hardware & URI schemes
  if (isMobile && (/^(?:open|launch|start)\s+(?:the\s+|my\s+)?camera$/.test(text) || text === 'camera')) {
    return makeWebResult('Open Camera', 'Opening your phone camera…', undefined, 'COMPLETED', true);
  }
  const callM = text.match(/^(?:call|dial)\s+([+\d\s\-()]{3,})$/);
  if (callM) {
    const num = callM[1].replace(/[^\d+]/g, '');
    return makeWebResult(`Call ${num}`, `Ready to dial ${num}`, `tel:${num}`);
  }
  if (/^(?:open\s+)?(?:phone|dialer|keypad)$/.test(text)) {
    return makeWebResult('Open Dialer', 'Opening phone dialer', 'tel:');
  }
  if (/^(?:open\s+)?(?:messages?|sms)$/.test(text)) {
    return makeWebResult('Open Messages', 'Opening SMS app', 'sms:');
  }
  if (/^(?:open\s+)?(?:mail|email)$/.test(text)) {
    return makeWebResult('Open Email', 'Opening email app', 'mailto:');
  }
  const navM = text.match(/^(?:navigate to|directions to|take me to)\s+(.+)$/);
  if (navM) {
    const q = navM[1].trim();
    return makeWebResult(`Navigate to ${q}`, `Opening directions to "${q}"`, `https://www.google.com/maps/search/?api=1&query=${encodeURIComponent(q)}`);
  }

  // Direct domain URL (e.g. "open example.com")
  const domM = text.match(/^(?:open|go to|visit)\s+([a-z0-9\-]+\.[a-z]{2,}(?:\/\S*)?)$/i);
  if (domM) {
    return makeWebResult(`Open ${domM[1]}`, `Opening ${domM[1]}`, `https://${domM[1]}`);
  }

  // 1. Dynamic AI resolver via Vercel serverless /api/resolve (retry once on transient timeout/5xx)
  let missingKey = false;
  let apiError = '';
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const resp = await fetch('/api/resolve', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ command: trimmed, platform }),
        signal: AbortSignal.timeout(12000),
      });
      if (resp.ok) {
        const data = await resp.json();
        let finalUrl: string | undefined = data.url;
        let fallbackWebUrl: string | undefined;
        if (isAndroid && (data.android_package || data.app_uri)) {
          // Prefer launching the INSTALLED app directly without forcing Play Store redirect!
          const intentUrl = buildAndroidAppIntent(data.android_package, data.app_uri);
          if (intentUrl) {
            if (data.url && /^https?:\/\//i.test(data.url) && !data.url.includes('play.google.com')) {
              fallbackWebUrl = data.url;
            }
            finalUrl = intentUrl;
          }
        } else if (platform === 'ios' && data.app_uri) {
          if (data.url && /^https?:\/\//i.test(data.url)) fallbackWebUrl = data.url;
          finalUrl = data.app_uri;
        }
        return makeWebResult(
          data.intent || 'Command',
          data.message || 'Done.',
          finalUrl,
          data.status || 'COMPLETED',
          Boolean(data.trigger_camera && isMobile),
          fallbackWebUrl,
        );
      }
      if (resp.status === 503) {
        try {
          const errJson = await resp.json();
          if (errJson?.missing_key) {
            missingKey = true;
            break;
          }
        } catch {}
        missingKey = true;
        break;
      }
      apiError = `HTTP ${resp.status}`;
    } catch (e: any) {
      apiError = e?.name === 'TimeoutError' ? 'timeout' : 'network';
    }
  }

  // 2. Honest fallback without misblaming GEMINI_API_KEY unless the server actually reported 503 missing_key
  if (missingKey) {
    return makeWebResult(
      'API Key Missing',
      `Set GEMINI_API_KEY in Vercel → Settings → Environment Variables and redeploy to enable dynamic AI resolution.`,
      `https://www.google.com/search?q=${encodeURIComponent(trimmed)}`,
      'FAILED',
    );
  }

  const openM = text.match(/^(?:open|launch|start|play)\s+(?:the\s+|my\s+)?(.+?)(?:\s+app)?$/);
  if (openM) {
    const target = openM[1].trim();
    return makeWebResult(
      `Find ${target}`,
      `AI resolver hit a temporary error (${apiError || 'unavailable'}). Tap below to search "${target}".`,
      `https://www.google.com/search?q=${encodeURIComponent(target)}`,
      'FAILED',
    );
  }

  return makeWebResult(
    `Search "${trimmed}"`,
    `AI resolver hit a temporary error (${apiError || 'unavailable'}). Tap below to search.`,
    `https://www.google.com/search?q=${encodeURIComponent(trimmed)}`,
    'FAILED',
  );
}
