import { CommandExecutionResult } from '../types';

export interface WebFallbackOutcome {
  result: CommandExecutionResult;
  openUrl?: string;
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

const LOCAL_ONLY_RE = /\b(notepad|calc|calculator|paint|explorer|cmd|powershell|terminal|vizedraw|excel|word|powerpoint|vscode|vs code|camera|settings|click|scroll|type |write |press |hotkey|minimize|maximize|close window|unmute|mute|fullscreen|rewind|forward|skip ad)\b/i;

function makeWebResult(intent: string, message: string, url?: string, status: string = 'COMPLETED'): WebFallbackOutcome {
  return {
    openUrl: url,
    result: {
      status,
      user_intent: intent,
      actions: [
        {
          action: url ? 'open_url' : 'respond',
          execution_success: status === 'COMPLETED',
          message,
          verification: {
            status: status === 'COMPLETED' ? 'SUCCESS' : 'INCONCLUSIVE',
            message: url ? `Web Mode: ${url}` : 'Web Mode (no PC backend connected)',
          },
          url,
        } as any,
      ],
    },
  };
}

/**
 * Client-side Web Commander fallback used automatically on mobile or Vercel
 * whenever no Windows PC backend is connected. Never fakes local .exe launches.
 */
export function runWebCommanderFallback(rawCommand: string): WebFallbackOutcome {
  let text = rawCommand.trim().toLowerCase().replace(/[?!.,;:]+$/g, '').trim();
  text = text
    .replace(/\byou\s+tube\b/g, 'youtube')
    .replace(/\bflip\s+kart\b/g, 'flipkart')
    .replace(/\bwhats\s+app\b/g, 'whatsapp')
    .replace(/\binsta\s+gram\b/g, 'instagram');
  text = text.replace(/^(?:(?:hey|ok|okay|please|and|then|now|also|can you|could you)\s+)+/i, '').trim();

  if (!text) {
    return makeWebResult('Greeting', 'Listening. Try opening a website, searching YouTube/Flipkart, or connect your PC backend in Settings.');
  }

  // Greetings / identity / time / date
  if (['hi', 'hello', 'hey', 'hey commander', 'good morning', 'good afternoon', 'good evening'].includes(text)) {
    const h = new Date().getHours();
    const g = h < 12 ? 'Good morning' : h < 17 ? 'Good afternoon' : 'Good evening';
    return makeWebResult(
      'Greeting',
      `${g}! Running in Web Mode (no PC backend connected). I can open websites and searches right here, or connect your Windows PC in Settings for full local app & desktop control.`,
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
      'In Web Mode I can open websites (YouTube, Flipkart, Amazon, Google, Instagram, etc.), search the web, and tell time/date. To launch local Windows apps, click, scroll, or read your screen, connect your PC backend URL in Settings.',
    );
  }

  const clauseText = text.replace(/\s*[,;:\-]+\s*/g, ' ').trim();
  const siteNames = Object.keys(KNOWN_SITES).sort((a, b) => b.length - a.length);
  const siteAlt = siteNames.map((s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|');
  const qual = '(?:\\s+(?:browser|tab|window|page|app|site|website))?';

  // Search/play <query> in/on <site>
  const revSearch = clauseText.match(new RegExp(`^(?:search|find|look up|play|buy|shop for)\\s+(?:for\\s+)?(.+?)\\s+(?:in|on|from)\\s+(?:the\\s+)?(${siteAlt})${qual}$`));
  if (revSearch) {
    const query = revSearch[1].replace(/^(?:on|about|for|the)\s+/i, '').trim();
    const site = revSearch[2];
    const url = SITE_SEARCH_URLS[site]?.(query) || `https://www.google.com/search?q=${encodeURIComponent(`site:${KNOWN_SITES[site].replace(/^https?:\/\//, '')} ${query}`)}`;
    return makeWebResult(`Search '${query}' on ${site}`, `Opening ${site} search for "${query}"`, url);
  }

  // In/open <site> search/play <query>
  const fwdSearch = clauseText.match(new RegExp(`^(?:in|on|open|go to|from)\\s+(?:the\\s+)?(${siteAlt})${qual}(?:\\s+and)?\\s+(?:search|find|look up|play|buy|shop for)\\s+(?:for\\s+)?(.+)$`));
  if (fwdSearch) {
    const site = fwdSearch[1];
    const query = fwdSearch[2].replace(/^(?:on|about|for|the)\s+/i, '').trim();
    const url = SITE_SEARCH_URLS[site]?.(query) || `https://www.google.com/search?q=${encodeURIComponent(`site:${KNOWN_SITES[site].replace(/^https?:\/\//, '')} ${query}`)}`;
    return makeWebResult(`Search '${query}' on ${site}`, `Opening ${site} search for "${query}"`, url);
  }

  // Login on known site
  const loginM = clauseText.match(new RegExp(`^(?:open|go to|in|on)\\s+(?:the\\s+)?(${siteAlt})${qual}(?:\\s+and)?\\s+(?:log\\s*in|sign\\s*in)`));
  if (loginM && SITE_LOGIN_URLS[loginM[1]]) {
    const site = loginM[1];
    return makeWebResult(`Open ${site} login`, `Opening ${site} login page`, SITE_LOGIN_URLS[site]);
  }

  // Play <song> -> YouTube search
  const playM = clauseText.match(/^play\s+(.+)$/);
  if (playM && !['pause', 'music', 'song', 'this', 'that', 'it'].includes(playM[1])) {
    const q = playM[1].replace(/\s+on\s+youtube$/i, '').trim();
    return makeWebResult(`Play '${q}' on YouTube`, `Opening YouTube for "${q}"`, SITE_SEARCH_URLS.youtube(q));
  }

  // Generic search / google
  const searchM = clauseText.match(/^(?:search|google|look up)\s+(?:for\s+|on google\s+)?(.+)$/);
  if (searchM) {
    const q = searchM[1].trim();
    return makeWebResult(`Search Google for '${q}'`, `Opening Google search for "${q}"`, SITE_SEARCH_URLS.google(q));
  }

  // Open known website
  if (/\b(?:open|launch|go to|visit|start)\b/.test(clauseText) || KNOWN_SITES[clauseText]) {
    for (const site of siteNames) {
      if (new RegExp(`\\b${site.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\b`).test(clauseText)) {
        return makeWebResult(`Open ${site}`, `Opening ${site}`, KNOWN_SITES[site]);
      }
    }
    const domM = clauseText.match(/^(?:open|go to|visit)\s+([a-z0-9\-]+\.[a-z]{2,}(?:\/\S*)?)$/);
    if (domM) {
      const url = `https://${domM[1]}`;
      return makeWebResult(`Open ${domM[1]}`, `Opening ${domM[1]}`, url);
    }
  }

  // Honest message for local desktop / Windows app commands when no backend is connected
  if (LOCAL_ONLY_RE.test(text)) {
    return makeWebResult(
      'PC Backend Required',
      `"${rawCommand}" needs your Windows PC backend connected. Open Settings → Backend Connection and enter your PC URL (http://127.0.0.1:8000 on the PC, or your HTTPS tunnel URL on mobile).`,
      undefined,
      'FAILED',
    );
  }

  return makeWebResult(
    'Web Mode Fallback',
    `No PC backend connected. I can open websites/searches (e.g. "open YouTube", "search laptop on Flipkart"), or connect your PC backend URL in Settings for full desktop control.`,
    undefined,
    'FAILED',
  );
}
