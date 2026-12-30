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

export function isAndroidBrowser(): boolean {
  if (typeof navigator === 'undefined') return false;
  return /Android/i.test(navigator.userAgent);
}

const KNOWN_SITES: Record<string, string> = {
  youtube: 'https://www.youtube.com',
  google: 'https://www.google.com',
  gmail: 'https://mail.google.com',
  flipkart: 'https://www.flipkart.com',
  amazon: 'https://www.amazon.in',
  myntra: 'https://www.myntra.com',
  meesho: 'https://www.meesho.com',
  swiggy: 'https://www.swiggy.com',
  zomato: 'https://www.zomato.com',
  instagram: 'https://www.instagram.com',
  whatsapp: 'https://web.whatsapp.com',
  telegram: 'https://t.me',
  twitter: 'https://x.com',
  x: 'https://x.com',
  facebook: 'https://www.facebook.com',
  github: 'https://github.com',
  reddit: 'https://www.reddit.com',
  linkedin: 'https://www.linkedin.com',
  netflix: 'https://www.netflix.com',
  chatgpt: 'https://chatgpt.com',
  spotify: 'https://open.spotify.com',
  maps: 'https://maps.google.com',
  'google maps': 'https://maps.google.com',
  drive: 'https://drive.google.com',
  'google drive': 'https://drive.google.com',
  canva: 'https://www.canva.com',
  figma: 'https://www.figma.com',
  hotstar: 'https://www.hotstar.com',
  prime: 'https://www.primevideo.com',
  'prime video': 'https://www.primevideo.com',
  paytm: 'https://paytm.com',
  phonepe: 'https://www.phonepe.com',
};

const ANDROID_PACKAGES: Record<string, { pkg: string; label: string; web?: string }> = {
  bgmi: { pkg: 'com.pubg.imobile', label: 'BGMI' },
  'battlegrounds mobile india': { pkg: 'com.pubg.imobile', label: 'BGMI' },
  pubg: { pkg: 'com.pubg.imobile', label: 'BGMI' },
  'free fire': { pkg: 'com.dts.freefireth', label: 'Free Fire' },
  freefire: { pkg: 'com.dts.freefireth', label: 'Free Fire' },
  'call of duty': { pkg: 'com.activision.callofduty.shooter', label: 'Call of Duty Mobile' },
  cod: { pkg: 'com.activision.callofduty.shooter', label: 'Call of Duty Mobile' },
  snapchat: { pkg: 'com.snapchat.android', label: 'Snapchat' },
  instagram: { pkg: 'com.instagram.android', label: 'Instagram', web: 'https://www.instagram.com' },
  whatsapp: { pkg: 'com.whatsapp', label: 'WhatsApp', web: 'https://web.whatsapp.com' },
  youtube: { pkg: 'com.google.android.youtube', label: 'YouTube', web: 'https://www.youtube.com' },
  spotify: { pkg: 'com.spotify.music', label: 'Spotify', web: 'https://open.spotify.com' },
  telegram: { pkg: 'org.telegram.messenger', label: 'Telegram', web: 'https://t.me' },
  netflix: { pkg: 'com.netflix.mediaclient', label: 'Netflix', web: 'https://www.netflix.com' },
  flipkart: { pkg: 'com.flipkart.android', label: 'Flipkart', web: 'https://www.flipkart.com' },
  amazon: { pkg: 'in.amazon.mShop.android.shopping', label: 'Amazon', web: 'https://www.amazon.in' },
  maps: { pkg: 'com.google.android.apps.maps', label: 'Google Maps', web: 'https://maps.google.com' },
  'google maps': { pkg: 'com.google.android.apps.maps', label: 'Google Maps', web: 'https://maps.google.com' },
  gmail: { pkg: 'com.google.android.gm', label: 'Gmail', web: 'https://mail.google.com' },
  paytm: { pkg: 'net.one97.paytm', label: 'Paytm', web: 'https://paytm.com' },
  phonepe: { pkg: 'com.phonepe.app', label: 'PhonePe', web: 'https://www.phonepe.com' },
  gpay: { pkg: 'com.google.android.apps.nbu.paisa.user', label: 'Google Pay' },
  'google pay': { pkg: 'com.google.android.apps.nbu.paisa.user', label: 'Google Pay' },
  swiggy: { pkg: 'in.swiggy.android', label: 'Swiggy', web: 'https://www.swiggy.com' },
  zomato: { pkg: 'com.application.zomato', label: 'Zomato', web: 'https://www.zomato.com' },
  myntra: { pkg: 'com.myntra.android', label: 'Myntra', web: 'https://www.myntra.com' },
  meesho: { pkg: 'com.meesho.supply', label: 'Meesho', web: 'https://www.meesho.com' },
};

const SITE_SEARCH_URLS: Record<string, (q: string) => string> = {
  youtube: (q) => `https://www.youtube.com/results?search_query=${encodeURIComponent(q)}`,
  flipkart: (q) => `https://www.flipkart.com/search?q=${encodeURIComponent(q)}`,
  amazon: (q) => `https://www.amazon.in/s?k=${encodeURIComponent(q)}`,
  myntra: (q) => `https://www.myntra.com/${encodeURIComponent(q)}`,
  meesho: (q) => `https://www.meesho.com/search?q=${encodeURIComponent(q)}`,
  github: (q) => `https://github.com/search?q=${encodeURIComponent(q)}`,
  reddit: (q) => `https://www.reddit.com/search/?q=${encodeURIComponent(q)}`,
  google: (q) => `https://www.google.com/search?q=${encodeURIComponent(q)}`,
};

const SITE_LOGIN_URLS: Record<string, string> = {
  flipkart: 'https://www.flipkart.com/account/login',
  amazon: 'https://www.amazon.in/ap/signin',
  instagram: 'https://www.instagram.com/accounts/login/',
  facebook: 'https://www.facebook.com/login/',
  github: 'https://github.com/login',
  linkedin: 'https://www.linkedin.com/login',
  gmail: 'https://accounts.google.com/',
  google: 'https://accounts.google.com/',
  netflix: 'https://www.netflix.com/login',
};

const PC_DESKTOP_ONLY_RE = /\b(notepad|vizedraw|excel|word|powerpoint|vscode|vs code|powershell|cmd|terminal|click|scroll|type |write |press |hotkey|minimize|maximize|close window|unmute|mute|fullscreen|rewind|forward|skip ad)\b/i;

function androidIntentUrl(pkg: string, fallbackWeb?: string): string {
  const fb = fallbackWeb || `https://play.google.com/store/apps/details?id=${pkg}`;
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
            message: url ? 'Tap Open if blocked by browser' : 'Web Mode',
          },
          url,
        } as any,
      ],
    },
  };
}

/**
 * Client-side Web & Mobile Commander fallback used when no PC backend is connected.
 * On Android/iOS it supports phone Camera capture, Dialer/SMS/Mail/Maps, and native
 * Android app launch intents (BGMI, Instagram, WhatsApp, YouTube, Spotify, etc.).
 */
export function runWebCommanderFallback(rawCommand: string): WebFallbackOutcome {
  const isMobile = isMobileBrowser();
  const isAndroid = isAndroidBrowser();

  let text = rawCommand.trim().toLowerCase().replace(/[?!.,;:]+$/g, '').trim();
  text = text
    .replace(/\byou\s+tube\b/g, 'youtube')
    .replace(/\bflip\s+kart\b/g, 'flipkart')
    .replace(/\bwhats\s+app\b/g, 'whatsapp')
    .replace(/\binsta\s+gram\b/g, 'instagram')
    .replace(/\bfree\s+fire\b/g, 'freefire')
    .replace(/\bb\s*g\s*m\s*i\b/g, 'bgmi');
  text = text.replace(/^(?:(?:hey|ok|okay|please|and|then|now|also|can you|could you)\s+)+/i, '').trim();

  if (!text) {
    return makeWebResult('Greeting', 'Tap the mic and say a command (e.g. "open Instagram", "open camera", "open BGMI", or "search latest songs on YouTube").');
  }

  // Greetings / identity / time / date
  if (['hi', 'hello', 'hey', 'hey commander', 'good morning', 'good afternoon', 'good evening'].includes(text)) {
    const h = new Date().getHours();
    const g = h < 12 ? 'Good morning' : h < 17 ? 'Good afternoon' : 'Good evening';
    return makeWebResult(
      'Greeting',
      isMobile
        ? `${g}! Mobile mode is ready — try "open camera", "open Instagram", "open BGMI", "call 911", or "search latest songs on YouTube".`
        : `${g}! Web Mode is ready. I can open websites and searches right here, or run the local backend on a Windows PC for full desktop control.`,
    );
  }
  if (/what(?:'s| is) the time|current time|time now|tell me the time/.test(text)) {
    return makeWebResult('Tell time', `It's ${new Date().toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })}.`);
  }
  if (/what(?:'s| is) (?:the |today'?s )?date|today'?s date|what day is it/.test(text)) {
    return makeWebResult('Tell date', `Today is ${new Date().toLocaleDateString([], { weekday: 'long', month: 'long', day: 'numeric', year: 'numeric' })}.`);
  }
  if (/who are you|what are you|what can you do|help/.test(text)) {
    return makeWebResult(
      'Capabilities',
      isMobile
        ? 'On mobile I can open Camera, Dialer/SMS/Email, Google Maps, popular Android apps (BGMI, Instagram, WhatsApp, YouTube, Spotify, etc.), and search the web.'
        : 'In Web Mode I can open websites, run searches, and tell time/date. Run the Windows backend on your PC for local apps, clicks, typing, and OCR.',
    );
  }

  // 1. Phone Camera trigger (works natively on Android & iOS via capture sheet!)
  if (/\b(?:open|launch|start)\s+(?:the\s+|my\s+)?camera\b/.test(text) || text === 'camera') {
    if (isMobile) {
      return makeWebResult('Open Camera', 'Opening your phone camera… (If blocked by browser, tap the mic/camera icon again.)', undefined, 'COMPLETED', true);
    }
    return makeWebResult('Open Camera', 'Camera trigger is ready on mobile. On a Windows PC, run the local backend to launch the Camera app.', undefined, 'FAILED');
  }

  // 2. Phone Dialer / Call / SMS / Email
  const callM = text.match(/^(?:call|dial)\s+([+\d\s\-()]{3,})$/);
  if (callM) {
    const num = callM[1].replace(/[^\d+]/g, '');
    return makeWebResult(`Call ${num}`, `Tap to dial ${num}`, `tel:${num}`);
  }
  if (/^(?:open\s+)?(?:phone|dialer|keypad)$/.test(text)) {
    return makeWebResult('Open Phone Dialer', 'Opening phone dialer', 'tel:');
  }
  if (/^(?:open\s+)?(?:messages?|sms)$/.test(text)) {
    return makeWebResult('Open Messages', 'Opening SMS messages', 'sms:');
  }
  if (/^(?:open\s+)?(?:mail|email)$/.test(text)) {
    return makeWebResult('Open Email', 'Opening email app', 'mailto:');
  }

  // 3. Google Maps navigation
  const mapM = text.match(/^(?:navigate to|directions to|find on maps?|open maps? for)\s+(.+)$/);
  if (mapM) {
    const dest = mapM[1].trim();
    return makeWebResult(`Navigate to ${dest}`, `Opening Google Maps for "${dest}"`, `https://www.google.com/maps/search/?api=1&query=${encodeURIComponent(dest)}`);
  }

  const clauseText = text.replace(/\s*[,;:\-]+\s*/g, ' ').trim();
  const siteNames = Object.keys(KNOWN_SITES).sort((a, b) => b.length - a.length);
  const siteAlt = siteNames.map((s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|');
  const qual = '(?:\\s+(?:browser|tab|window|page|app|site|website))?';

  // 4. Search/play <query> in/on <site>
  const revSearch = clauseText.match(new RegExp(`^(?:search|find|look up|play|buy|shop for)\\s+(?:for\\s+)?(.+?)\\s+(?:in|on|from)\\s+(?:the\\s+)?(${siteAlt})${qual}$`));
  if (revSearch) {
    const query = revSearch[1].replace(/^(?:on|about|for|the)\s+/i, '').trim();
    const site = revSearch[2];
    const url = SITE_SEARCH_URLS[site]?.(query) || `https://www.google.com/search?q=${encodeURIComponent(`site:${KNOWN_SITES[site].replace(/^https?:\/\//, '')} ${query}`)}`;
    return makeWebResult(`Search '${query}' on ${site}`, `Opening ${site} search for "${query}"`, url);
  }

  // 5. In/open <site> search/play <query>
  const fwdSearch = clauseText.match(new RegExp(`^(?:in|on|open|go to|from)\\s+(?:the\\s+)?(${siteAlt})${qual}(?:\\s+and)?\\s+(?:search|find|look up|play|buy|shop for)\\s+(?:for\\s+)?(.+)$`));
  if (fwdSearch) {
    const site = fwdSearch[1];
    const query = fwdSearch[2].replace(/^(?:on|about|for|the)\s+/i, '').trim();
    const url = SITE_SEARCH_URLS[site]?.(query) || `https://www.google.com/search?q=${encodeURIComponent(`site:${KNOWN_SITES[site].replace(/^https?:\/\//, '')} ${query}`)}`;
    return makeWebResult(`Search '${query}' on ${site}`, `Opening ${site} search for "${query}"`, url);
  }

  // 6. Login on known site
  const loginM = clauseText.match(new RegExp(`^(?:open|go to|in|on)\\s+(?:the\\s+)?(${siteAlt})${qual}(?:\\s+and)?\\s+(?:log\\s*in|sign\\s*in)`));
  if (loginM && SITE_LOGIN_URLS[loginM[1]]) {
    const site = loginM[1];
    return makeWebResult(`Open ${site} login`, `Opening ${site} login page`, SITE_LOGIN_URLS[site]);
  }

  // 7. Play <song> -> YouTube search
  const playM = clauseText.match(/^play\s+(.+)$/);
  if (playM && !['pause', 'music', 'song', 'this', 'that', 'it'].includes(playM[1])) {
    const q = playM[1].replace(/\s+on\s+youtube$/i, '').trim();
    return makeWebResult(`Play '${q}' on YouTube`, `Opening YouTube for "${q}"`, SITE_SEARCH_URLS.youtube(q));
  }

  // 8. Generic search / google
  const searchM = clauseText.match(/^(?:search|google|look up)\s+(?:for\s+|on google\s+)?(.+)$/);
  if (searchM) {
    const q = searchM[1].trim();
    return makeWebResult(`Search Google for '${q}'`, `Opening Google search for "${q}"`, SITE_SEARCH_URLS.google(q));
  }

  // 9. Native Android app intent launch (e.g. "open BGMI", "open Instagram", "open WhatsApp", "open Free Fire")
  const hasOpenVerb = /\b(?:open|launch|go to|visit|start|play)\b/.test(clauseText);
  const pkgKeys = Object.keys(ANDROID_PACKAGES).sort((a, b) => b.length - a.length);
  if (hasOpenVerb || ANDROID_PACKAGES[clauseText]) {
    if (isAndroid) {
      for (const k of pkgKeys) {
        if (new RegExp(`\\b${k.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\b`).test(clauseText)) {
          const info = ANDROID_PACKAGES[k];
          return makeWebResult(`Open ${info.label}`, `Tap Open App to launch ${info.label}`, androidIntentUrl(info.pkg, info.web));
        }
      }
    }

    // Known website fallback (desktop & iOS)
    for (const site of siteNames) {
      if (new RegExp(`\\b${site.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\b`).test(clauseText)) {
        return makeWebResult(`Open ${site}`, `Opening ${site}`, KNOWN_SITES[site]);
      }
    }

    // Direct domain
    const domM = clauseText.match(/^(?:open|go to|visit)\s+([a-z0-9\-]+\.[a-z]{2,}(?:\/\S*)?)$/);
    if (domM) {
      return makeWebResult(`Open ${domM[1]}`, `Opening ${domM[1]}`, `https://${domM[1]}`);
    }

    // Unknown app name on Android -> Play Store / app search button instead of "PC Backend Required"!
    const appM = clauseText.match(/^(?:open|launch|start)\s+(?:the\s+|my\s+)?(.+?)(?:\s+app)?$/);
    if (isAndroid && appM && !PC_DESKTOP_ONLY_RE.test(appM[1])) {
      const appLabel = appM[1].trim();
      return makeWebResult(
        `Find ${appLabel}`,
        `Mobile browsers can only launch known app links directly. Tap below to open "${appLabel}" from Google Play Store.`,
        `https://play.google.com/store/search?q=${encodeURIComponent(appLabel)}&c=apps`,
      );
    }
  }

  // 10. Honest message for desktop-only commands
  if (PC_DESKTOP_ONLY_RE.test(text)) {
    return makeWebResult(
      isMobile ? 'Not Supported in Mobile Browser' : 'Windows Backend Required',
      isMobile
        ? `"${rawCommand}" requires a desktop PC. Mobile browsers cannot click inside other apps, scroll OS windows, or launch PC programs.`
        : `"${rawCommand}" needs the Windows backend running on this PC (http://127.0.0.1:8000).`,
      undefined,
      'FAILED',
    );
  }

  return makeWebResult(
    isMobile ? 'Mobile Mode' : 'Web Mode',
    isMobile
      ? `Try "open camera", "open BGMI", "open Instagram", "call <number>", "navigate to <place>", or "search <query> on YouTube".`
      : `I can open websites and searches (e.g. "open YouTube", "search laptop on Flipkart"), or run the Windows backend on this PC for desktop control.`,
    undefined,
    'FAILED',
  );
}
