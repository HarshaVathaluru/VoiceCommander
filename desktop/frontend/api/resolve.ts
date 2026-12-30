const SYSTEM_PROMPT = `
You are AI Voice Commander's dynamic Web & Mobile resolver.
Given a user voice/text command and device platform ("android", "ios", or "desktop"),
return ONLY valid JSON (no markdown fences) with this exact schema:
{
  "intent": "short 2-5 word label",
  "message": "concise 1-2 sentence response describing the action or answer",
  "url": "optional https://, tel:, sms:, mailto:, or geo: URL",
  "android_package": "optional real Android package name ONLY when platform is android and user asks to open an installed app/game (e.g. com.example.app)",
  "trigger_camera": false,
  "status": "COMPLETED"
}

Rules:
- Fix STT spelling mistakes and phonetic errors naturally before deciding the action.
- If the user asks to open a website or search inside a website, return its real official URL or search URL in "url".
- If platform is "android" and the user asks to open a mobile app or game, return its real Google Play package name in "android_package" and a safe official web or Play Store fallback in "url".
- If platform is "android" or "ios" and the user asks to open the camera, set "trigger_camera": true.
- For calls, SMS, emails, or map navigation, use tel:, sms:, mailto:, or https://www.google.com/maps/search/?api=1&query=...
- For general knowledge questions, time, math, or conversation, answer concisely in "message" with no "url".
- Never invent unsafe schemes (no javascript:, data:, file:).
`;

function isSafeUrl(u: unknown): u is string {
  if (typeof u !== 'string') return false;
  return /^(https?:\/\/|tel:|sms:|mailto:|geo:)/i.test(u.trim());
}

function isValidPackage(p: unknown): p is string {
  if (typeof p !== 'string') return false;
  return /^[a-z][a-z0-9_]*(\.[a-z0-9_]+)+$/i.test(p.trim());
}

export default async function handler(req: any, res: any) {
  if (req.method !== 'POST') {
    return res.status(405).json({ error: 'Method not allowed' });
  }

  const apiKey = process.env.GEMINI_API_KEY || '';
  if (!apiKey.trim()) {
    return res.status(503).json({ error: 'GEMINI_API_KEY not configured on Vercel' });
  }

  let body = req.body;
  if (typeof body === 'string') {
    try { body = JSON.parse(body); } catch { body = {}; }
  }
  const command = String(body?.command || '').trim();
  const platform = String(body?.platform || 'desktop').toLowerCase();

  if (!command) {
    return res.status(400).json({ error: 'Missing command' });
  }

  const primaryModel = process.env.GEMINI_MODEL || 'gemini-3.1-flash-lite';
  const models = primaryModel === 'gemini-3-flash-preview' ? [primaryModel] : [primaryModel, 'gemini-3-flash-preview'];

  const payload = {
    contents: [
      {
        parts: [
          { text: SYSTEM_PROMPT },
          { text: `Platform: ${platform}\nUser command: ${JSON.stringify(command)}` },
        ],
      },
    ],
    generationConfig: {
      temperature: 0.2,
      maxOutputTokens: 512,
      response_mime_type: 'application/json',
    },
  };

  for (const model of models) {
    try {
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), 7000);
      const resp = await fetch(
        `https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`,
        {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            'x-goog-api-key': apiKey,
          },
          body: JSON.stringify(payload),
          signal: controller.signal,
        },
      );
      clearTimeout(timer);

      if (!resp.ok) continue;
      const data = await resp.json();
      let raw = data?.candidates?.[0]?.content?.parts?.[0]?.text || '';
      raw = raw.trim();
      if (raw.startsWith('```')) {
        raw = raw.replace(/^```(?:json)?/i, '').replace(/```$/, '').trim();
      }
      const parsed = JSON.parse(raw);

      return res.status(200).json({
        intent: String(parsed.intent || 'Command').slice(0, 80),
        message: String(parsed.message || 'Done.'),
        url: isSafeUrl(parsed.url) ? parsed.url.trim() : undefined,
        android_package: isValidPackage(parsed.android_package) ? parsed.android_package.trim() : undefined,
        trigger_camera: Boolean(parsed.trigger_camera),
        status: parsed.status === 'FAILED' ? 'FAILED' : 'COMPLETED',
      });
    } catch {
      continue;
    }
  }

  return res.status(502).json({ error: 'Upstream AI resolver unavailable' });
}
