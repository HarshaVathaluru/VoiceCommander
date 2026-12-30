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

function buildAndroidIntent(pkg: string, fallbackUrl?: string): string {
  const fb = fallbackUrl || `https://play.google.com/store/apps/details?id=${pkg}`;
  return `intent://#Intent;package=${pkg};action=android.intent.action.MAIN;category=android.intent.category.LAUNCHER;S.browser_fallback_url=${encodeURIComponent(fb)};end`;
}

function makeWebResult(
  intent: string,
  message: string,
  url?: string,
  status: string = 'COMPLETED',
  triggerCamera: boolean = false,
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
            message: url ? 'Tap button below if blocked by browser' : 'Web Mode',
          },
          url,
        } as any,
      ],
    },
  };
}

/**
 * Dynamic, zero-hardcoded-list Web & Mobile command resolver.
 * 1. Handles standard device URI schemes (camera capture, tel:, sms:, mailto:, maps, domains, time/date).
 * 2. Calls Vercel's /api/resolve AI endpoint dynamically for ANY app, website, search, or question.
 * 3. If /api/resolve has no GEMINI_API_KEY configured yet, falls back dynamically to Play Store / Google search.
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

  // Standard local device clocks (no network needed)
  if (/what(?:'s| is) the time|current time|time now|tell me the time/.test(text)) {
    return makeWebResult('Tell time', `It's ${new Date().toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })}.`);
  }
  if (/what(?:'s| is) (?:the |today'?s )?date|today'?s date|what day is it/.test(text)) {
    return makeWebResult('Tell date', `Today is ${new Date().toLocaleDateString([], { weekday: 'long', month: 'long', day: 'numeric', year: 'numeric' })}.`);
  }

  // Standard browser/OS hardware & URI schemes (no hardcoded app catalog!)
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

  // 1. Dynamic AI resolver via Vercel serverless /api/resolve (works for ANY app, site, search, or question!)
  try {
    const resp = await fetch('/api/resolve', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ command: trimmed, platform }),
      signal: AbortSignal.timeout(8000),
    });
    if (resp.ok) {
      const data = await resp.json();
      let finalUrl: string | undefined = data.url;
      if (isAndroid && data.android_package) {
        finalUrl = buildAndroidIntent(data.android_package, data.url);
      }
      return makeWebResult(
        data.intent || 'Command',
        data.message || 'Done.',
        finalUrl,
        data.status || 'COMPLETED',
        Boolean(data.trigger_camera && isMobile),
      );
    }
  } catch {
    // Fall through cleanly to dynamic search below
  }

  // 2. Dynamic no-key fallback: Play Store app lookup on Android, Google search everywhere else
  const openM = text.match(/^(?:open|launch|start|play)\s+(?:the\s+|my\s+)?(.+?)(?:\s+app)?$/);
  if (openM) {
    const target = openM[1].trim();
    if (isAndroid) {
      return makeWebResult(
        `Open ${target}`,
        `Tap below to find or launch "${target}" via Google Play Store (add GEMINI_API_KEY in Vercel to resolve apps & sites directly with AI).`,
        `https://play.google.com/store/search?q=${encodeURIComponent(target)}&c=apps`,
      );
    }
    return makeWebResult(
      `Search ${target}`,
      `Searching for "${target}" (add GEMINI_API_KEY in Vercel to resolve URLs & answers dynamically with AI).`,
      `https://www.google.com/search?q=${encodeURIComponent(target)}`,
    );
  }

  return makeWebResult(
    `Search "${trimmed}"`,
    `Searching the web for "${trimmed}" (add GEMINI_API_KEY in Vercel for full AI answers & direct app resolution).`,
    `https://www.google.com/search?q=${encodeURIComponent(trimmed)}`,
  );
}
