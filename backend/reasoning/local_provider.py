"""
Local Deterministic & Conversational Reasoning Provider.
Provides instant, offline, privacy-preserving command understanding without network or API keys.
Handles desktop operations, web searches, media/system controls, browser shortcuts,
multi-turn references ("close it", "type that"), ambiguity detection, and natural
conversational responses (Hey Google / Astra style).
"""

from __future__ import annotations

import logging
import re
from datetime import datetime
from typing import Any, Dict, List, Optional

from .base_provider import AIReasoningProvider
from .schema import ActionProposal, CommandPlan, TargetSpec

logger = logging.getLogger(__name__)

AMBIGUOUS_TRIGGERS = {
    "click that", "click it", "select this", "open that", "do it",
    "click here", "press it", "choose that", "select that",
}

KNOWN_SITES = {
    "instagram": "https://www.instagram.com",
    "youtube": "https://www.youtube.com",
    "google": "https://www.google.com",
    "gmail": "https://mail.google.com",
    "twitter": "https://twitter.com",
    "x": "https://x.com",
    "facebook": "https://www.facebook.com",
    "github": "https://github.com",
    "reddit": "https://reddit.com",
    "linkedin": "https://www.linkedin.com",
    "netflix": "https://www.netflix.com",
    "chatgpt": "https://chatgpt.com",
    "whatsapp": "https://web.whatsapp.com",
    "spotify web": "https://open.spotify.com",
    "maps": "https://maps.google.com",
    "google maps": "https://maps.google.com",
    "google drive": "https://drive.google.com",
    "drive": "https://drive.google.com",
    "canva": "https://www.canva.com",
    "figma": "https://www.figma.com",
    "flipkart": "https://www.flipkart.com",
    "amazon": "https://www.amazon.in",
    "myntra": "https://www.myntra.com",
    "meesho": "https://www.meesho.com",
    "swiggy": "https://www.swiggy.com",
    "zomato": "https://www.zomato.com",
}

SITE_SEARCH_URLS = {
    "flipkart": "https://www.flipkart.com/search?q={q}",
    "amazon": "https://www.amazon.in/s?k={q}",
    "myntra": "https://www.myntra.com/{q}",
    "meesho": "https://www.meesho.com/search?q={q}",
    "youtube": "https://www.youtube.com/results?search_query={q}",
    "github": "https://github.com/search?q={q}",
    "reddit": "https://www.reddit.com/search/?q={q}",
    "google": "https://www.google.com/search?q={q}",
}

SITE_LOGIN_URLS = {
    "flipkart": "https://www.flipkart.com/account/login",
    "amazon": "https://www.amazon.in/ap/signin",
    "instagram": "https://www.instagram.com/accounts/login/",
    "facebook": "https://www.facebook.com/login/",
    "github": "https://github.com/login",
    "linkedin": "https://www.linkedin.com/login",
    "gmail": "https://accounts.google.com/",
    "google": "https://accounts.google.com/",
    "twitter": "https://x.com/i/flow/login",
    "netflix": "https://www.netflix.com/login",
}

APP_DEFINITIONS = [
    (["excel", "spreadsheet", "ms excel", "microsoft excel"], "excel", "Microsoft Excel"),
    (["word", "winword", "ms word", "microsoft word", "doc"], "word", "Microsoft Word"),
    (["powerpoint", "ppt", "powerpnt", "slides", "presentation"], "powerpoint", "Microsoft PowerPoint"),
    (["notepad", "text editor", "blank note", "note pad"], "notepad", "Notepad"),
    (["calculator", "calc", "do some math"], "calc", "Calculator"),
    (["calendar", "calender", "schedule", "events"], "calendar", "Calendar"),
    (["chrome", "google chrome", "browser"], "chrome", "Google Chrome"),
    (["edge", "msedge", "microsoft edge"], "edge", "Microsoft Edge"),
    (["paint", "mspaint"], "paint", "Paint"),
    (["explorer", "files", "file explorer", "my computer"], "explorer", "File Explorer"),
    (["cmd", "command prompt", "terminal"], "terminal", "Terminal"),
    (["spotify", "music"], "spotify", "Spotify"),
    (["settings", "control panel", "system settings"], "settings", "Windows Settings"),
    (["camera", "webcam"], "camera", "Camera"),
    (["clock", "alarm", "timer"], "clock", "Clock"),
    (["store", "microsoft store"], "store", "Microsoft Store"),
    (["vscode", "vs code", "visual studio code", "code editor"], "code", "VS Code"),
]


class LocalReasoningProvider(AIReasoningProvider):
    async def plan_command(
        self,
        user_utterance: str,
        screen_observation: Optional[Dict[str, Any]] = None,
        recent_context: Optional[List[Dict[str, Any]]] = None,
    ) -> CommandPlan:
        return self.resolve_intent(user_utterance, screen_observation, recent_context)

    def _respond_plan(self, intent: str, reply: str, confidence: float = 0.94) -> CommandPlan:
        return CommandPlan(
            user_intent=intent,
            proposals=[
                ActionProposal(
                    action="respond",
                    target=TargetSpec(description="Spoken conversational reply"),
                    parameters={"text": reply},
                    expected_result=reply,
                    confidence=confidence,
                    risk="low",
                )
            ],
        )

    def resolve_intent(
        self,
        user_utterance: str,
        screen_observation: Optional[Dict[str, Any]] = None,
        recent_context: Optional[List[Dict[str, Any]]] = None,
    ) -> CommandPlan:
        raw = user_utterance.strip()
        text = re.sub(r"[?!.,;:]+$", "", raw.lower().strip()).strip()
        # Normalize common STT splits & spelling glitches
        text = re.sub(r"\byou\s+tube\b", "youtube", text)
        text = re.sub(r"\bflip\s+kart\b", "flipkart", text)
        text = re.sub(r"\bnote\s+pad\b", "notepad", text)
        text = re.sub(r"\bwhats\s+app\b", "whatsapp", text)
        text = re.sub(r"\binsta\s+gram\b", "instagram", text)
        text = re.sub(r"\bskip\s+add?s?\b", "skip ad", text)
        text = re.sub(r"\bfull\s+screen\b", "fullscreen", text)
        text = re.sub(r"\btheat(?:er|re)\s+mode\b", "theater mode", text)
        text = re.sub(r"\bun\s+mute\b", "unmute", text)
        # Strip leading conversational connectors & fillers repeatedly
        filler_re = re.compile(
            r"^(?:and|then|now|also|next|so|uh|um|well|alright|okay|ok|please|can you|could you|would you|hey|yo)\s+",
            re.IGNORECASE,
        )
        for _ in range(4):
            if text in ("hey", "hey there", "ok", "okay", "and", "so", "well"):
                break
            m = filler_re.match(text)
            if not m:
                break
            rest = text[m.end():].strip()
            if not rest or rest in ("google", "commander", "astra"):
                break
            text = rest

        if not text:
            return self._respond_plan("Greeting", "I'm listening. How can I help you?")

        # Detect explicit request for a new browser tab (default is ALWAYS reuse existing tab!)
        wants_new_tab = bool(re.search(r"\b(?:in a new tab|in new tab|on a new tab|in another tab|new tab)\b", text))
        if wants_new_tab and text not in ("new tab", "open new tab", "open a new tab"):
            text = re.sub(r"\b(?:in a new tab|in new tab|on a new tab|in another tab)\b", "", text).strip()
            # Handle "open new tab in [the] youtube" -> "open youtube" with new_tab=True
            nt_site = re.match(r"^open\s+(?:a\s+)?new\s+tab\s+(?:in|on|for|to|with)\s+(?:the\s+)?(.+)$", text)
            if nt_site:
                text = f"open {nt_site.group(1).strip()}"

        # 1. Ambiguity detection
        if text in AMBIGUOUS_TRIGGERS:
            return CommandPlan(
                user_intent="Ambiguous target referenced",
                proposals=[
                    ActionProposal(
                        action="ask_user",
                        target=TargetSpec(description="Ambiguous target on screen"),
                        expected_result="User clarifies intended target",
                        confidence=0.4,
                        risk="low",
                        requires_clarification=True,
                        clarification_question="Which button or item on the screen would you like me to click?",
                    )
                ],
            )

        # 2. Conversational Astra / Hey Google style replies
        if text in ("hi", "hello", "hey", "hey there", "yo", "good morning", "good afternoon", "good evening"):
            hour = datetime.now().hour
            greet = "Good morning" if hour < 12 else "Good afternoon" if hour < 17 else "Good evening"
            return self._respond_plan("Greeting", f"{greet}! I'm online and ready. What would you like me to do?")

        if text in ("who are you", "what are you", "what is your name", "whats your name", "what's your name"):
            return self._respond_plan(
                "Identity",
                "I'm AI Voice Commander, your live Windows desktop assistant. I can open apps, search the web, control windows, type text, scroll, and answer quick questions.",
            )

        if text in ("what can you do", "help", "commands", "how do you work"):
            return self._respond_plan(
                "Capabilities",
                "You can ask me to open any app or website, search Google or YouTube, type text, scroll, click on screen elements, manage windows, control media or volume, or ask the time and date.",
            )

        if re.search(r"\b(?:what(?:'s| is) the time|what time is it|current time|time now|tell me the time)\b", text):
            now_str = datetime.now().strftime("%I:%M %p").lstrip("0")
            return self._respond_plan("Tell time", f"It's {now_str}.")

        if re.search(r"\b(?:what(?:'s| is) (?:the |today'?s )?date|what day is it|today'?s date)\b", text):
            date_str = datetime.now().strftime("%A, %B %d, %Y")
            return self._respond_plan("Tell date", f"Today is {date_str}.")

        if text in ("thank you", "thanks", "thanks a lot", "appreciate it"):
            return self._respond_plan("Acknowledgement", "You're welcome! Let me know if you need anything else.")

        if text in ("how are you", "how are you doing"):
            return self._respond_plan("Small talk", "Running smoothly and ready to help. What's next?")

        # 3. Multi-turn reference resolution ("close it", "type that")
        last_turn = recent_context[-1] if recent_context and len(recent_context) > 0 else None

        if text in ("close it", "close this", "close the app", "close the window", "close window", "close", "exit"):
            target_app = (last_turn.get("target_app") if last_turn else None) or "active"
            return CommandPlan(
                user_intent="Close active window",
                proposals=[
                    ActionProposal(
                        action="close_window",
                        target=TargetSpec(description=f"Close {target_app} window", application=target_app),
                        parameters={"title": "" if target_app == "active" else target_app},
                        expected_result="Target window closed",
                        confidence=0.9,
                        risk="low",
                    )
                ],
            )

        if text.startswith("close ") and len(text.split()) >= 2:
            target = text[6:].strip()
            if target in ("tab", "this tab", "current tab"):
                return CommandPlan(
                    user_intent="Close browser tab",
                    proposals=[
                        ActionProposal(
                            action="hotkey",
                            target=TargetSpec(description="Close current tab"),
                            parameters={"keys": ["ctrl", "w"]},
                            expected_result="Current tab closed",
                            confidence=0.94,
                            risk="low",
                        )
                    ],
                )
            return CommandPlan(
                user_intent=f"Close {target}",
                proposals=[
                    ActionProposal(
                        action="close_window",
                        target=TargetSpec(description=f"Close {target} window", application=target),
                        parameters={"title": target},
                        expected_result=f"{target} window closed",
                        confidence=0.9,
                        risk="low",
                    )
                ],
            )

        if text.startswith("type that") or text == "paste that":
            previous_text = ""
            if last_turn:
                previous_text = last_turn.get("user_text", "")
            return CommandPlan(
                user_intent=f"Type '{previous_text}' from previous context",
                proposals=[
                    ActionProposal(
                        action="type_text",
                        target=TargetSpec(description="Active input field"),
                        parameters={"text": previous_text},
                        expected_result=f"Text '{previous_text}' entered into active field",
                        confidence=0.88,
                        risk="medium",
                    )
                ],
            )

        # 4. Type text intent (checked early so words like "save" or "open" inside dictated text stay literal)
        for prefix in ("type ", "write ", "enter text ", "input ", "dictate "):
            if raw.lower().startswith(prefix):
                content = raw[len(prefix):].strip(' "\'')
                return CommandPlan(
                    user_intent=f"Type '{content}'",
                    proposals=[
                        ActionProposal(
                            action="type_text",
                            target=TargetSpec(description="Active document or text field"),
                            parameters={"text": content},
                            expected_result=f"Text '{content}' is entered into active window",
                            confidence=0.93,
                            risk="medium",
                        )
                    ],
                )
            if text.startswith(prefix):
                content = text[len(prefix):].strip(' "\'')
                return CommandPlan(
                    user_intent=f"Type '{content}'",
                    proposals=[
                        ActionProposal(
                            action="type_text",
                            target=TargetSpec(description="Active document or text field"),
                            parameters={"text": content},
                            expected_result=f"Text '{content}' is entered into active window",
                            confidence=0.93,
                            risk="medium",
                        )
                    ],
                )

        # 5. Multi-step In-Browser Site Workflows
        # Site qualifier suffix like "youtube browser", "flipkart tab", "amazon window", "youtube page"
        _site_qual = r"(?:\s+(?:browser|tab|window|page|app|site|website|chrome|edge))?"
        _site_names = sorted(set(list(SITE_SEARCH_URLS.keys()) + list(KNOWN_SITES.keys())), key=len, reverse=True)
        _site_alt = "|".join(re.escape(s) for s in _site_names)

        def _build_site_search_plan(site: str, query: str, followup: str = "", verb: str = "search") -> CommandPlan:
            from urllib.parse import quote_plus
            query = re.sub(r"^(?:on|about|for|the)\s+", "", query.strip(), flags=re.IGNORECASE).strip()
            tmpl = SITE_SEARCH_URLS.get(site)
            if tmpl:
                url = tmpl.format(q=quote_plus(query))
            else:
                domain = KNOWN_SITES[site].replace("https://", "").replace("http://", "").rstrip("/")
                url = f"https://www.google.com/search?q={quote_plus('site:' + domain + ' ' + query)}"
            action_label = "Play" if verb == "play" else "Search"
            proposals = [
                ActionProposal(
                    action="launch_app",
                    target=TargetSpec(description=f"{site.title()} search: {query}", application="chrome"),
                    parameters={"app_name": "chrome", "url": url, "new_tab": wants_new_tab},
                    expected_result=f"Opened {site.title()} search for '{query}'",
                    confidence=0.96,
                    risk="low",
                )
            ]
            intent = f"{action_label} '{query}' on {site.title()}"
            # When user explicitly says "play <song>" on YouTube, search AND auto-click the first non-ad song!
            if verb == "play" and site == "youtube" and not followup:
                proposals.append(
                    ActionProposal(
                        action="wait",
                        target=TargetSpec(description="Wait for YouTube results to load"),
                        parameters={"seconds": 2.6},
                        expected_result="YouTube search results loaded",
                        confidence=0.95,
                        risk="low",
                    )
                )
                proposals.append(
                    ActionProposal(
                        action="click",
                        target=TargetSpec(description="first song"),
                        parameters={"ordinal": 1, "item_kind": "song"},
                        expected_result=f"Started playing '{query}' on YouTube",
                        confidence=0.92,
                        risk="low",
                    )
                )
                return CommandPlan(user_intent=intent, proposals=proposals)
            if followup in ("add to cart", "add to bag"):
                proposals.append(
                    ActionProposal(
                        action="wait",
                        target=TargetSpec(description="Wait for page to load"),
                        parameters={"seconds": 2.5},
                        expected_result="Search results loaded",
                        confidence=0.95,
                        risk="low",
                    )
                )
                proposals.append(
                    ActionProposal(
                        action="respond",
                        target=TargetSpec(description="Guide user to select item for cart"),
                        parameters={
                            "text": f"I opened {site.title()} search results for {query}. Open the product you want and say 'add to cart' and I'll click it for you."
                        },
                        expected_result="User guided on next step",
                        confidence=0.95,
                        risk="low",
                    )
                )
                intent = f"Search '{query}' on {site.title()} and prepare cart"
            return CommandPlan(user_intent=intent, proposals=proposals)

        # Normalize commas/dashes after site clauses so "in the youtube browser, search latest songs" parses cleanly
        clause_text = re.sub(r"\s*[,;:\-]+\s*", " ", text).strip()

        # 5a-1. "search/find/play <query> in/on/from [the] <site> [browser|tab|window|page]"
        rev_site_search_match = re.match(
            rf"^(search|find|look up|play|buy|shop for)\s+(?:for\s+)?(.+?)\s+(?:in|on|from)\s+(?:the\s+)?({_site_alt}){_site_qual}(?:\s+and\s+(add to cart|add to bag|open first|click first|buy now))?$",
            clause_text,
        )
        if rev_site_search_match:
            verb = rev_site_search_match.group(1).strip().lower()
            query = rev_site_search_match.group(2).strip()
            site = rev_site_search_match.group(3).strip().lower()
            followup = (rev_site_search_match.group(4) or "").strip().lower()
            if query in ("this song", "that song", "the song", "this video", "that video", "the video", "this", "that", "this one", "it"):
                kind = "video" if "video" in query else "song"
                return CommandPlan(
                    user_intent=f"Play visible {kind}",
                    proposals=[
                        ActionProposal(
                            action="click",
                            target=TargetSpec(description=f"first {kind}"),
                            parameters={"ordinal": 1, "item_kind": kind},
                            expected_result=f"Started playing the {kind}",
                            confidence=0.94,
                            risk="low",
                        )
                    ],
                )
            if query:
                return _build_site_search_plan(site, query, followup, verb=verb)

        # 5a-2. "in/on/open/go to/from [the] <site> [browser|tab|window|page] [and] search/find/play/buy <query> [and <followup>]"
        site_search_match = re.match(
            rf"^(?:in|on|open|go to|from)\s+(?:the\s+)?({_site_alt}){_site_qual}(?:\s+and)?\s+(search|find|look up|play|buy|shop for)\s+(?:for\s+)?(.+?)(?:\s+and\s+(add to cart|add to bag|open first|click first|buy now))?$",
            clause_text,
        )
        if site_search_match:
            site = site_search_match.group(1).strip().lower()
            verb = site_search_match.group(2).strip().lower()
            query = site_search_match.group(3).strip()
            followup = (site_search_match.group(4) or "").strip().lower()
            if query in ("this song", "that song", "the song", "this video", "that video", "the video", "this", "that", "this one", "it"):
                kind = "video" if "video" in query else "song"
                return CommandPlan(
                    user_intent=f"Play visible {kind}",
                    proposals=[
                        ActionProposal(
                            action="click",
                            target=TargetSpec(description=f"first {kind}"),
                            parameters={"ordinal": 1, "item_kind": kind},
                            expected_result=f"Started playing the {kind}",
                            confidence=0.94,
                            risk="low",
                        )
                    ],
                )
            if query:
                return _build_site_search_plan(site, query, followup, verb=verb)

        # 5b. "open/in [the] <site> [browser|tab|window] [and] login [as/with <identifier>]"
        login_match = re.match(
            rf"^(?:open|go to|in|on)\s+(?:the\s+)?([a-z0-9.\-]+){_site_qual}(?:\s+and)?\s+(?:log\s*in|sign\s*in)(?:\s+(?:as|with|using)\s+(.+))?$",
            clause_text,
        )
        if login_match:
            site = login_match.group(1).strip().lower()
            identifier = (login_match.group(2) or "").strip()
            login_url = SITE_LOGIN_URLS.get(site) or KNOWN_SITES.get(site)
            if not login_url and "." in site:
                login_url = f"https://{site}"
            if login_url:
                proposals = [
                    ActionProposal(
                        action="launch_app",
                        target=TargetSpec(description=f"{site.title()} login page", application="chrome"),
                        parameters={"app_name": "chrome", "url": login_url, "new_tab": wants_new_tab},
                        expected_result=f"Opened {site.title()} login page",
                        confidence=0.95,
                        risk="low",
                    ),
                ]
                if identifier:
                    proposals.append(
                        ActionProposal(
                            action="wait",
                            target=TargetSpec(description="Wait for login page"),
                            parameters={"seconds": 2.5},
                            expected_result="Login form loaded",
                            confidence=0.95,
                            risk="low",
                        )
                    )
                    proposals.append(
                        ActionProposal(
                            action="respond",
                            target=TargetSpec(description="Login confirmation step"),
                            parameters={
                                "text": f"I opened {site.title()} login. For your security, please click the login field and confirm your OTP or password directly."
                            },
                            expected_result="Prompted user to complete secure login",
                            confidence=0.95,
                            risk="low",
                        )
                    )
                return CommandPlan(
                    user_intent=f"Open {site.title()} login",
                    proposals=proposals,
                )

        # 5c. In-page browser actions ("add to cart", "add to bag", "buy now")
        if text in ("add to cart", "add to bag", "click add to cart"):
            return CommandPlan(
                user_intent="Click Add to Cart on active page",
                proposals=[
                    ActionProposal(
                        action="click",
                        target=TargetSpec(description="Add to Cart"),
                        parameters={},
                        expected_result="Clicked Add to Cart button on active page",
                        confidence=0.9,
                        risk="low",
                    )
                ],
            )

        # 5c-2. Ordinal result click/play ("click on first", "click the first song in the open YouTube", "play the first song")
        ord_map = {"first": 1, "1st": 1, "second": 2, "2nd": 2, "third": 3, "3rd": 3, "fourth": 4, "4th": 4, "fifth": 5, "5th": 5}
        ord_click = re.match(
            r"^(?:click|tap|press|select|open|play)\s+(?:on\s+)?(?:the\s+)?(first|1st|second|2nd|third|3rd|fourth|4th|fifth|5th)(?:\s+(?:visible|visual|shown|top))?(?:\s+(song|video|result|item|product|track|movie|one|link))?(?:\s+(?:in|on|from)\s+(?:the\s+)?(?:my\s+|opened\s+|open\s+|current\s+|active\s+)?(?:youtube|flipkart|amazon|myntra|meesho|chrome|edge|browser|tab|page|window|screen|here)(?:\s+(?:browser|tab|window|page))?)?$",
            text,
        )
        if ord_click:
            ord_word = ord_click.group(1)
            item_kind = ord_click.group(2) or "result"
            ord_num = ord_map[ord_word]
            desc = f"{ord_word} {item_kind}"
            return CommandPlan(
                user_intent=f"Click {desc}",
                proposals=[
                    ActionProposal(
                        action="click",
                        target=TargetSpec(description=desc),
                        parameters={"ordinal": ord_num, "item_kind": item_kind},
                        expected_result=f"Clicked the {desc}",
                        confidence=0.94,
                        risk="low",
                    )
                ],
            )

        # 5c-3. Explicit click/tap/press/select command BEFORE launch check (so "click ... in the open youtube" never re-opens YouTube!)
        for click_prefix in ("click on ", "click ", "tap on ", "tap ", "press ", "select "):
            if text.startswith(click_prefix):
                raw_target = re.sub(r"^(?:the|a|an)\s+", "", text[len(click_prefix):].strip(' "\'')).strip()
                # Strip trailing location phrase like "in the open youtube" / "on my youtube"
                raw_target = re.sub(
                    r"\s+(?:in|on|from)\s+(?:the\s+)?(?:my\s+|opened\s+|open\s+|current\s+|active\s+)?(?:youtube|flipkart|amazon|myntra|meesho|chrome|edge|browser|tab|page|window|screen)(?:\s+(?:browser|tab|window|page))?$",
                    "",
                    raw_target,
                ).strip()
                if not raw_target:
                    break
                # Detect optional ordinal (e.g. "first visual song om pa wapa lyrics" -> ordinal=1 + fuzzy text match!)
                params: Dict[str, Any] = {}
                for word, idx in ord_map.items():
                    if re.search(rf"\b{word}\b", raw_target):
                        params["ordinal"] = idx
                        break
                return CommandPlan(
                    user_intent=f"Click '{raw_target}'",
                    proposals=[
                        ActionProposal(
                            action="click",
                            target=TargetSpec(description=raw_target),
                            parameters=params,
                            expected_result=f"Clicked '{raw_target}'",
                            confidence=0.92,
                            risk="low",
                        )
                    ],
                )

        # 5d. Web Search & Play intents ("play this song", "play <song>", "search youtube for lofi", "google python")
        # 5d-0. "play this song" / "play that video" / "play this one" -> click first visible non-ad song on page!
        play_this_match = re.match(
            r"^(?:play|open|start)\s+(?:this|that|the)(?:\s+(?:visible|visual|current|top))?(?:\s+(song|video|track|music|one|result))?(?:\s+(?:in|on|from)\s+(?:the\s+)?(?:my\s+|opened\s+|open\s+|current\s+|active\s+)?(?:youtube|chrome|edge|browser|tab|page|window|screen))?$",
            text,
        )
        if play_this_match and play_this_match.group(1):
            kind = play_this_match.group(1)
            return CommandPlan(
                user_intent=f"Play visible {kind}",
                proposals=[
                    ActionProposal(
                        action="click",
                        target=TargetSpec(description=f"first {kind}"),
                        parameters={"ordinal": 1, "item_kind": kind},
                        expected_result=f"Started playing the {kind}",
                        confidence=0.94,
                        risk="low",
                    )
                ],
            )
        if text in ("play this", "play that", "play this one", "play it"):
            return CommandPlan(
                user_intent="Play first visible song",
                proposals=[
                    ActionProposal(
                        action="click",
                        target=TargetSpec(description="first song"),
                        parameters={"ordinal": 1, "item_kind": "song"},
                        expected_result="Started playing the first visible song",
                        confidence=0.92,
                        risk="low",
                    )
                ],
            )

        yt_match = re.match(r"^(search|find|play)\s+(?:on\s+)?youtube\s+(?:for\s+)?(.+)$", text)
        if yt_match:
            verb = yt_match.group(1).strip().lower()
            query = yt_match.group(2).strip()
            from urllib.parse import quote_plus
            return _build_site_search_plan("youtube", query, verb=verb)

        play_match = re.match(r"^play\s+(.+)$", text)
        if play_match:
            query = play_match.group(1).strip()
            # Strip trailing "on youtube" / "in youtube" / "in the open youtube"
            query = re.sub(
                r"\s+(?:in|on|from)\s+(?:the\s+)?(?:my\s+|opened\s+|open\s+|current\s+|active\s+)?youtube(?:\s+(?:browser|tab|window|page))?$",
                "",
                query,
            ).strip()
            if query and query not in ("pause", "music", "song", "audio", "media", "video"):
                return _build_site_search_plan("youtube", query, verb="play")

        search_match = re.match(r"^(?:search|google|look up|find online)\s+(?:for\s+|on google\s+)?(.+)$", text)
        if search_match:
            query = search_match.group(1).strip()
            from urllib.parse import quote_plus
            active_title = (screen_observation or {}).get("active_window_title", "").lower()
            # If user says "search <query>" while already inside YouTube/Flipkart/Amazon/GitHub/Reddit, search there!
            for active_site, tmpl in SITE_SEARCH_URLS.items():
                if active_site != "google" and active_site in active_title and not text.startswith("google "):
                    return CommandPlan(
                        user_intent=f"Search '{query}' on {active_site.title()}",
                        proposals=[
                            ActionProposal(
                                action="launch_app",
                                target=TargetSpec(description=f"{active_site.title()} search: {query}", application="chrome"),
                                parameters={"app_name": "chrome", "url": tmpl.format(q=quote_plus(query)), "new_tab": wants_new_tab},
                                expected_result=f"Search results opened on {active_site.title()} for {query}",
                                confidence=0.94,
                                risk="low",
                            )
                        ],
                    )
            return CommandPlan(
                user_intent=f"Search Google for '{query}'",
                proposals=[
                    ActionProposal(
                        action="launch_app",
                        target=TargetSpec(description=f"Google search: {query}", application="chrome"),
                        parameters={"app_name": "chrome", "url": f"https://www.google.com/search?q={quote_plus(query)}", "new_tab": wants_new_tab},
                        expected_result=f"Search results opened for {query}",
                        confidence=0.94,
                        risk="low",
                    )
                ],
            )

        # 6. Video Player Controls (focus browser first so YouTube shortcuts actually work!)
        active_title_low = (screen_observation or {}).get("active_window_title", "").lower()
        yt_like_active = any(k in active_title_low for k in ("youtube", "netflix", "vimeo", "prime video", "hotstar"))

        video_controls = [
            (("unmute the video", "unmute video", "unmute it", "unmute this", "unmute youtube", "turn sound on", "sound on", "audio on", "enable sound", "turn on audio", "turn on sound"), "press_key", {"key": "m", "focus_browser": True}, "Unmute video"),
            (("mute the video", "mute video", "mute it", "mute this", "mute youtube", "turn sound off", "sound off", "audio off", "disable sound", "turn off audio", "turn off sound"), "press_key", {"key": "m", "focus_browser": True}, "Mute video"),
            (("pause the video", "pause video", "pause it", "pause this", "stop the video", "stop video"), "press_key", {"key": "k", "focus_browser": True}, "Pause video"),
            (("resume the video", "resume video", "resume it", "resume this", "continue the video", "play the video", "play video"), "press_key", {"key": "k", "focus_browser": True}, "Resume video"),
            (("fullscreen", "go fullscreen", "enter fullscreen", "make it fullscreen", "make fullscreen", "maximize video"), "press_key", {"key": "f", "focus_browser": True}, "Toggle fullscreen"),
            (("exit fullscreen", "leave fullscreen", "normal screen", "small screen"), "press_key", {"key": "f", "focus_browser": True}, "Exit fullscreen"),
            (("theater mode", "theatre mode", "wide mode"), "press_key", {"key": "t", "focus_browser": True}, "Toggle theater mode"),
            (("captions", "subtitles", "turn on captions", "turn off captions", "turn on subtitles", "turn off subtitles", "enable captions", "disable captions"), "press_key", {"key": "c", "focus_browser": True}, "Toggle captions"),
            (("rewind", "go back 10 seconds", "back 10 seconds", "rewind 10 seconds", "skip back"), "press_key", {"key": "j", "focus_browser": True}, "Rewind 10 seconds"),
            (("fast forward", "forward 10 seconds", "skip forward", "skip 10 seconds", "ahead 10 seconds"), "press_key", {"key": "l", "focus_browser": True}, "Forward 10 seconds"),
            (("next video", "play next video", "play next song"), "hotkey", {"keys": ["shift", "n"], "focus_browser": True}, "Next video"),
            (("previous video", "play previous video", "play previous song"), "hotkey", {"keys": ["shift", "p"], "focus_browser": True}, "Previous video"),
        ]
        if text in ("skip ad", "skip ads", "skip this ad", "skip"):
            return CommandPlan(
                user_intent="Click Skip Ad",
                proposals=[
                    ActionProposal(
                        action="click",
                        target=TargetSpec(description="skip ad", application="chrome"),
                        parameters={},
                        expected_result="Skipped YouTube ad",
                        confidence=0.95,
                        risk="low",
                    )
                ],
            )
        for phrases, act, params, intent in video_controls:
            if text in phrases:
                return CommandPlan(
                    user_intent=intent,
                    proposals=[
                        ActionProposal(
                            action=act,
                            target=TargetSpec(description=intent, application="chrome"),
                            parameters=params,
                            expected_result=f"{intent} executed",
                            confidence=0.95,
                            risk="low",
                        )
                    ],
                )

        # Bare "mute" / "unmute": toggle YouTube player mute when video site is open, else system volume mute
        if text in ("mute", "unmute"):
            if yt_like_active:
                intent = "Unmute video" if text == "unmute" else "Mute video"
                return CommandPlan(
                    user_intent=intent,
                    proposals=[
                        ActionProposal(
                            action="press_key",
                            target=TargetSpec(description=intent, application="chrome"),
                            parameters={"key": "m", "focus_browser": True},
                            expected_result=f"{intent} executed",
                            confidence=0.95,
                            risk="low",
                        )
                    ],
                )

        # Flexible volume adjustments ("volume up a bit", "turn volume down", "increase the volume")
        if re.search(r"\b(?:volume up|increase (?:the )?volume|turn (?:the )?volume up|louder|raise (?:the )?volume)\b", text):
            return CommandPlan(
                user_intent="Volume up",
                proposals=[
                    ActionProposal(
                        action="press_key",
                        target=TargetSpec(description="Volume up"),
                        parameters={"key": "volumeup"},
                        expected_result="Volume increased",
                        confidence=0.95,
                        risk="low",
                    )
                ],
            )
        if re.search(r"\b(?:volume down|decrease (?:the )?volume|turn (?:the )?volume down|quieter|lower (?:the )?volume)\b", text):
            return CommandPlan(
                user_intent="Volume down",
                proposals=[
                    ActionProposal(
                        action="press_key",
                        target=TargetSpec(description="Volume down"),
                        parameters={"key": "volumedown"},
                        expected_result="Volume decreased",
                        confidence=0.95,
                        risk="low",
                    )
                ],
            )

        # 6b. Media, Volume, Browser & Editing Shortcuts
        shortcut_map = [
            (("volume up", "turn up the volume", "louder", "increase volume"), "press_key", {"key": "volumeup"}, "Volume up"),
            (("volume down", "turn down the volume", "quieter", "decrease volume"), "press_key", {"key": "volumedown"}, "Volume down"),
            (("mute", "mute audio", "mute sound", "mute volume", "unmute", "unmute audio"), "press_key", {"key": "volumemute"}, "Toggle audio mute"),
            (("play", "pause", "play pause", "pause music", "resume music", "play music"), "press_key", {"key": "playpause"}, "Play/Pause media"),
            (("next track", "next song", "skip song", "skip track"), "press_key", {"key": "nexttrack"}, "Next track"),
            (("previous track", "previous song", "last song"), "press_key", {"key": "prevtrack"}, "Previous track"),
            (("new tab", "open new tab", "open a new tab"), "hotkey", {"keys": ["ctrl", "t"]}, "Open new browser tab"),
            (("reopen tab", "restore tab"), "hotkey", {"keys": ["ctrl", "shift", "t"]}, "Reopen closed tab"),
            (("new window", "open new window"), "hotkey", {"keys": ["ctrl", "n"]}, "Open new window"),
            (("refresh", "reload", "refresh page", "reload page"), "press_key", {"key": "f5"}, "Refresh page"),
            (("go back", "navigate back", "back"), "hotkey", {"keys": ["alt", "left"]}, "Go back"),
            (("go forward", "navigate forward", "forward"), "hotkey", {"keys": ["alt", "right"]}, "Go forward"),
            (("zoom in",), "hotkey", {"keys": ["ctrl", "+"]}, "Zoom in"),
            (("zoom out",), "hotkey", {"keys": ["ctrl", "-"]}, "Zoom out"),
            (("reset zoom",), "hotkey", {"keys": ["ctrl", "0"]}, "Reset zoom"),
            (("copy", "copy that"), "hotkey", {"keys": ["ctrl", "c"]}, "Copy selection"),
            (("paste", "paste here"), "hotkey", {"keys": ["ctrl", "v"]}, "Paste clipboard"),
            (("cut", "cut that"), "hotkey", {"keys": ["ctrl", "x"]}, "Cut selection"),
            (("undo", "undo that"), "hotkey", {"keys": ["ctrl", "z"]}, "Undo last action"),
            (("redo",), "hotkey", {"keys": ["ctrl", "y"]}, "Redo action"),
            (("select all",), "hotkey", {"keys": ["ctrl", "a"]}, "Select all"),
            (("switch window", "next window", "alt tab"), "hotkey", {"keys": ["alt", "tab"]}, "Switch window"),
            (("show desktop", "minimize all", "go to desktop"), "hotkey", {"keys": ["win", "d"]}, "Show desktop"),
            (("take screenshot", "screenshot", "capture screen"), "hotkey", {"keys": ["win", "shift", "s"]}, "Open screenshot tool"),
            (("press enter", "hit enter", "enter"), "press_key", {"key": "enter"}, "Press Enter"),
            (("press escape", "escape"), "press_key", {"key": "esc"}, "Press Escape"),
            (("save", "save file", "save this", "hit save", "save document"), "hotkey", {"keys": ["ctrl", "s"]}, "Save current document"),
        ]
        for phrases, act, params, intent in shortcut_map:
            if text in phrases:
                return CommandPlan(
                    user_intent=intent,
                    proposals=[
                        ActionProposal(
                            action=act,
                            target=TargetSpec(description=intent),
                            parameters=params,
                            expected_result=f"{intent} executed",
                            confidence=0.95,
                            risk="low",
                        )
                    ],
                )

        # 7. Window state management ("minimize [app]", "maximize [app]") BEFORE launch check
        min_match = re.match(r"^minimize(?:\s+(?:the\s+)?(.+?)(?:\s+window)?)?$", text)
        if min_match:
            title = (min_match.group(1) or "").strip()
            if title in ("this", "it", "active", "current", "window", "app"):
                title = ""
            return CommandPlan(
                user_intent=f"Minimize {title or 'active window'}",
                proposals=[
                    ActionProposal(
                        action="minimize_window",
                        target=TargetSpec(description=title or "Active window"),
                        parameters={"title": title},
                        expected_result="Window minimized",
                        confidence=0.91,
                        risk="low",
                    )
                ],
            )

        max_match = re.match(r"^maximize(?:\s+(?:the\s+)?(.+?)(?:\s+window)?)?$", text)
        if max_match:
            title = (max_match.group(1) or "").strip()
            if title in ("this", "it", "active", "current", "window", "app"):
                title = ""
            return CommandPlan(
                user_intent=f"Maximize {title or 'active window'}",
                proposals=[
                    ActionProposal(
                        action="maximize_window",
                        target=TargetSpec(description=title or "Active window"),
                        parameters={"title": title},
                        expected_result="Window maximized",
                        confidence=0.91,
                        risk="low",
                    )
                ],
            )

        # 8. Switch / Focus window
        focus_match = re.match(r"^(?:switch to|focus|go to window|activate)\s+(.+)$", text)
        if focus_match:
            target = focus_match.group(1).strip()
            return CommandPlan(
                user_intent=f"Switch to {target}",
                proposals=[
                    ActionProposal(
                        action="activate_window",
                        target=TargetSpec(description=f"{target} window", application=target),
                        parameters={"title": target},
                        expected_result=f"{target} window brought to foreground",
                        confidence=0.91,
                        risk="low",
                    )
                ],
            )

        # 8. Web apps & dynamic app launching
        launch_verbs = ["open", "launch", "start", "run", "bring up", "fire up", "go to", "need a", "create a", "show"]
        has_launch_verb = any(re.search(r"\b" + re.escape(lv) + r"\b", text) for lv in launch_verbs)
        if not has_launch_verb:
            # Only treat bare app/site utterances as launch commands (1-2 words max)
            # so sentences like "Camera as ..." or "Chrome is slow" don't randomly launch apps.
            tokens = text.split()
            if len(tokens) <= 2:
                if text in KNOWN_SITES:
                    has_launch_verb = True
                elif any(text == syn for synonyms, _, _ in APP_DEFINITIONS for syn in synonyms):
                    has_launch_verb = True

        if has_launch_verb:
            # If user explicitly asks for a LOCAL/DESKTOP/INSTALLED app (e.g. "Open WhatsApp from local apps"),
            # NEVER hijack it to a web URL like web.whatsapp.com — launch the real installed Windows/Store app!
            wants_local_app = bool(
                re.search(
                    r"\b(?:from local apps?|local app|local apps|desktop app|desktop application|installed app|in my laptop|on my laptop|in laptop|on my pc|on this pc|from pc|from laptop|from windows)\b",
                    text,
                )
            )
            wants_web_explicit = bool(
                re.search(r"\b(?:in browser|on browser|in chrome|in edge|on chrome|website|web app|web version)\b", text)
            )

            # Specific web services first (skip when user asked for the local/desktop app!)
            if not (wants_local_app and not wants_web_explicit):
                for site_name, site_url in KNOWN_SITES.items():
                    if re.search(r"\b" + re.escape(site_name) + r"\b", text):
                        browser_app = "edge" if "edge" in text else "chrome"
                        return CommandPlan(
                            user_intent=f"Open {site_name.title()} in {browser_app.capitalize()}",
                            proposals=[
                                ActionProposal(
                                    action="launch_app",
                                    target=TargetSpec(description=f"{site_name.title()} web application", application=browser_app),
                                    parameters={"app_name": browser_app, "url": site_url, "new_tab": wants_new_tab},
                                    expected_result=f"{site_name.title()} opened in {browser_app}",
                                    confidence=0.96,
                                    risk="low",
                                )
                            ],
                        )

            # Known desktop utilities & aliases
            for synonyms, app_name, display_name in APP_DEFINITIONS:
                if any(re.search(r"\b" + re.escape(syn) + r"\b", text) for syn in synonyms):
                    return CommandPlan(
                        user_intent=f"Launch {display_name}",
                        proposals=[
                            ActionProposal(
                                action="launch_app",
                                target=TargetSpec(description=f"{display_name} application", application=app_name),
                                parameters={"app_name": app_name},
                                expected_result=f"{display_name} window is open",
                                confidence=0.96,
                                risk="low",
                            )
                        ],
                    )

            # Dynamic generic launch: "open <any app name or domain>"
            for pfx in ("open ", "launch ", "start ", "run ", "bring up ", "fire up ", "go to "):
                if text.startswith(pfx):
                    raw_target = text[len(pfx):].strip()
                    if not raw_target or raw_target in ("it", "this", "that", "the", "a", "an"):
                        break
                    # Check if URL/domain
                    if "." in raw_target and " " not in raw_target:
                        url = raw_target if "://" in raw_target else f"https://{raw_target}"
                        return CommandPlan(
                            user_intent=f"Open {raw_target}",
                            proposals=[
                                ActionProposal(
                                    action="launch_app",
                                    target=TargetSpec(description=f"{raw_target} website", application="chrome"),
                                    parameters={"app_name": "chrome", "url": url, "new_tab": wants_new_tab},
                                    expected_result=f"{raw_target} opened in browser",
                                    confidence=0.92,
                                    risk="low",
                                )
                            ],
                        )
                    # Strip conversational filler so "open vizedraw desktop application from local apps" -> "vizedraw"
                    noise_words = {
                        "app", "apps", "application", "applications", "program", "software",
                        "desktop", "local", "locally", "installed", "from", "in", "on", "my",
                        "the", "this", "that", "pc", "laptop", "computer", "windows", "please", "bro",
                    }
                    tokens = re.findall(r"[a-zA-Z0-9_\-]+", raw_target)
                    core_tokens = [t for t in tokens if t.lower() not in noise_words]
                    clean_app = " ".join(core_tokens if core_tokens else tokens).strip()
                    if clean_app:
                        return CommandPlan(
                            user_intent=f"Launch {clean_app.title()}",
                            proposals=[
                                ActionProposal(
                                    action="launch_app",
                                    target=TargetSpec(description=f"{clean_app.title()} application", application=clean_app),
                                    parameters={"app_name": clean_app},
                                    expected_result=f"{clean_app.title()} window is open",
                                    confidence=0.88,
                                    risk="low",
                                )
                            ],
                        )

        # 9. Click on OCR-recognized text
        for click_prefix in ("click on ", "click ", "press ", "select ", "tap "):
            if text.startswith(click_prefix):
                target_label = re.sub(r"^(?:the|a|an)\s+", "", text[len(click_prefix):].strip(' "\'')).strip()
                if not target_label:
                    break
                return CommandPlan(
                    user_intent=f"Click '{target_label}'",
                    proposals=[
                        ActionProposal(
                            action="click",
                            target=TargetSpec(description=target_label),
                            parameters={},
                            expected_result=f"Element '{target_label}' clicked",
                            confidence=0.88,
                            risk="low",
                        )
                    ],
                )

        # 10. Scroll intents
        if "scroll" in text or text in ("page down", "page up"):
            is_up = "up" in text or "top" in text or text == "page up"
            clicks = 5 if is_up else -5
            if "more" in text or "lot" in text or "fast" in text:
                clicks *= 2
            elif "little" in text or "bit" in text:
                clicks = 2 if is_up else -2
            direction = "up" if is_up else "down"
            return CommandPlan(
                user_intent=f"Scroll {direction}",
                proposals=[
                    ActionProposal(
                        action="scroll",
                        target=TargetSpec(description="Active scrollable window"),
                        parameters={"clicks": clicks, "direction": direction},
                        expected_result=f"Page scrolled {direction}",
                        confidence=0.95,
                        risk="low",
                    )
                ],
            )

        # 11. Default fallback: low-confidence clarification so Gemini API can step in if available
        return CommandPlan(
            user_intent="Unrecognized instruction",
            proposals=[
                ActionProposal(
                    action="ask_user",
                    target=TargetSpec(description="Command not understood"),
                    expected_result="User provides clearer instruction",
                    confidence=0.5,
                    risk="low",
                    requires_clarification=True,
                    clarification_question=f"I heard: '{user_utterance}'. Could you clarify what action you'd like me to take?",
                )
            ],
        )


local_provider = LocalReasoningProvider()
