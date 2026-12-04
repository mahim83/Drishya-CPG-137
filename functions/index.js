const { onCall, HttpsError } = require("firebase-functions/v2/https");
const { defineSecret } = require("firebase-functions/params");
const { initializeApp } = require("firebase-admin/app");
const { getFirestore, FieldValue } = require("firebase-admin/firestore");

initializeApp();
const db = getFirestore();

// Set once with:  firebase functions:secrets:set OPENAI_API_KEY
// Lives in Google Secret Manager — never in the APK, never in git.
const OPENAI_API_KEY = defineSecret("OPENAI_API_KEY");

/**
 * Answers "is this email or phone already registered?" during signup.
 *
 * This exists to close a real data leak. The signup screen has to make that check BEFORE
 * anyone is authenticated, and the only way to do it client-side was to query the users
 * collection directly — which required `allow read: if true` on /users, leaving every
 * user's name, email and phone number readable by anyone with the project id.
 *
 * Running the query here with admin credentials means the collection can be locked down to
 * its owner, and the caller learns exactly one bit: taken, or not.
 *
 * A note on what this deliberately does NOT solve: an unauthenticated endpoint that reports
 * whether an address is registered is an enumeration oracle by construction. Any signup
 * form that says "this email is already in use" is one. The point is that it now leaks one
 * boolean about an address the caller already had to know, instead of the entire user
 * table. Rate limiting (App Check, or a per-IP counter) is the next step if abuse appears.
 */
exports.accountExists = onCall(
  { region: "us-central1", cors: true },
  async (request) => {
    const email = String(request.data?.email ?? "").trim().toLowerCase();
    const phone = String(request.data?.phone ?? "").trim();
    // The caller may exclude themselves — used when an existing user edits their profile
    // and must not be told their own number is "already taken".
    const excludeUid = String(request.data?.excludeUid ?? "").trim();

    if (!email && !phone) {
      throw new HttpsError("invalid-argument", "Provide an email or a phone number.");
    }

    const matches = async (field, value) => {
      if (!value) return false;
      // Two documents is enough to answer even with an exclusion in play; fetching more
      // would read the collection for no gain.
      const snapshot = await db
        .collection("users")
        .where(field, "==", value)
        .limit(2)
        .get();
      return snapshot.docs.some((doc) => doc.id !== excludeUid);
    };

    const [emailTaken, phoneTaken] = await Promise.all([
      matches("email", email),
      matches("phone", phone),
    ]);

    // Booleans only. No document contents ever cross this boundary.
    return { emailTaken, phoneTaken, exists: emailTaken || phoneTaken };
  }
);

// ── Floor-plan ingestion ────────────────────────────────────────────────────────────────

/**
 * Cheap, fast, vision-capable chat model for scene descriptions and spoken questions.
 * (Floor plans use FLOOR_PLAN_MODEL below.) Not a reasoning model, so no `reasoning_effort`.
 */
const VISION_MODEL = "gpt-4o-mini";
/**
 * Floor plans need real spatial reasoning — which side a room is on, how far along a
 * corridor — and gpt-4o-mini got sides, scale and direction wrong on clean test plans while
 * reading every name correctly. It is a one-time setup call per building, so the larger
 * model's extra cost (a few cents a plan) is worth it. Scenes and questions stay on mini.
 */
const FLOOR_PLAN_MODEL = "gpt-4o";
/** Completion ceiling — a large building's graph is a few thousand tokens of JSON. */
const MAX_COMPLETION_TOKENS = 4096;
/**
 * Per-user ceiling on ingestions per UTC day. Mapping a building is a one-off setup task
 * (a handful of attempts at most); this exists only so a leaked or scripted account can't
 * run up the OpenAI bill.
 */
const DAILY_INGEST_LIMIT = 20;
/** ~6 MB of base64 ≈ 4.5 MB image. The app sends a ≤1600px JPEG, usually well under 1 MB. */
const MAX_IMAGE_BASE64_CHARS = 6 * 1024 * 1024;
const ALLOWED_MIME_TYPES = new Set(["image/jpeg", "image/png", "image/webp"]);

/**
 * The exact ingestion prompt, extended with an aliases request so the generated map plugs
 * straight into Drishya's voice-command matching.
 *
 * It lives HERE rather than in the app so this endpoint can only ever do one thing — read a
 * floor plan — and can't be repurposed as a free general-purpose OpenAI proxy.
 */
const FLOOR_PLAN_PROMPT = `You are converting a floor plan into a navigation graph for a blind person's walking guide. Where things are, and how far apart, matters more than anything else: a wrong side or a wrong distance walks someone into a wall.

Output ONLY one JSON object, no markdown, no other text:
{
  "name": "Short Place Name",
  "frame": "walker",
  "nodes": [
    { "id": "ROOM_ID", "displayName": "Room name as printed", "x": 0.0, "y": 0.0, "type": "landmark|junction", "aliases": ["SPOKEN SYNONYM"] }
  ],
  "edges": [
    { "from": "NODE_ID_1", "to": "NODE_ID_2" }
  ]
}

NODES
- List the entrance FIRST: the entrance, lobby, main door or marked start point (often green or arrowed). It is where the user starts.
- One "landmark" node for every labelled room or place. displayName is the label as printed; id is the label in UPPER_SNAKE_CASE ("Room 101" becomes "ROOM_101").
- One "junction" node wherever walkable paths meet, branch or turn. Junctions have no label; use ids J1, J2, J3 and so on.
- If the plan is drawn as dots joined by lines, every dot is a node: labelled dots are landmarks, unlabelled dots are junctions. Do not add, merge or drop dots.

EDGES
- Connect two nodes only where a walkable path (corridor, drawn line, doorway) joins them directly. A room off a corridor connects to the junction it branches from, not to the next room along.

COORDINATES, IN METRES, AS THE WALKER SEES THEM
- Put the entrance node at x = 0, y = 0.
- Imagine standing at the entrance, facing into the building. +y is straight ahead (the way you walk in), +x is to your RIGHT, -x is to your LEFT. A room ahead and to the right has positive x and positive y. Nothing is behind the entrance unless the plan really shows it there.
- Add "frame": "walker" at the top level of the JSON, next to "name".
- Use the plan's own measurements whenever it has any. If lengths are printed along paths (such as "3 m"), each connected pair of nodes must be exactly that far apart. If there is a grid ("grid line = 1 m") or a scale bar, measure with it. Do not ignore or round away printed lengths.
- Only if the plan gives no scale at all, estimate from ordinary sizes: a door is about 1 m wide, a room 3 to 5 m across.
- Keep straight corridors straight: nodes along one vertical corridor share the same x, and along one horizontal corridor the same y.

OTHER FIELDS
- "aliases": common spoken synonyms for a room (for example ["TOILET","RESTROOM"] for a washroom). Omit for junctions.
- "name": a short, speakable name for the place, at most 5 words: the building or floor title printed on the plan if there is one (for example "College Block C, First Floor"), otherwise a plain description of what it is (for example "Two-bedroom home" or "Office floor"). Leave out words like "sample", "map", "plan", "floor plan" and any numbering.`;

/**
 * The model is asked for WALKER coordinates (entrance at 0,0, +y straight ahead, +x to the
 * right) because that is how it reasons anyway: told to use image orientation (y down), it
 * still put "up the page" as +y on most test plans, and the app's Y-flip then placed every
 * room behind the entrance. Measured on the 7 sample maps with answer keys (Dec 2026):
 * forward/back correct went from 16/54 to 54/54, walking-distance error from ±5.6 m to ±1.8 m.
 *
 * The app's translator still expects IMAGE orientation and flips Y itself, so convert here
 * (y → −y). Keeping the wire format means apps already installed read the new maps correctly.
 * Anything unparseable is passed through untouched; the app rejects it with a clear reason.
 */
function toImageFrame(content) {
  let root;
  try {
    root = JSON.parse(content);
  } catch (e) {
    return content;
  }
  if (String(root?.frame ?? "").toLowerCase() !== "walker" || !Array.isArray(root.nodes)) return content;
  for (const node of root.nodes) {
    if (typeof node?.y === "number") node.y = -node.y;
  }
  delete root.frame;
  return JSON.stringify(root);
}

/**
 * Counts one ingestion against the caller's daily allowance, atomically.
 * Throws resource-exhausted once the allowance is spent. The quota collection is covered by
 * the default-deny rule in firestore.rules, so clients can neither read nor reset it.
 */
async function consumeIngestQuota(uid) {
  await consumeDailyQuota("ingest_quota", uid, DAILY_INGEST_LIMIT, "floor-plan");
}

/** One call against [uid]'s per-UTC-day allowance in [collection], atomically. */
async function consumeDailyQuota(collection, uid, limit, what) {
  const today = new Date().toISOString().slice(0, 10); // UTC yyyy-mm-dd
  const ref = db.collection(collection).doc(uid);
  await db.runTransaction(async (tx) => {
    const snap = await tx.get(ref);
    const data = snap.exists ? snap.data() : {};
    const count = data.day === today ? data.count || 0 : 0;
    if (count >= limit) {
      throw new HttpsError(
        "resource-exhausted",
        `Daily ${what} limit (${limit}) reached. Try again tomorrow.`
      );
    }
    tx.set(ref, { day: today, count: count + 1, updatedAt: FieldValue.serverTimestamp() });
  });
}

/** Validates the common { imageBase64, mimeType } payload; returns the pair. */
function readImage(data) {
  const imageBase64 = String(data?.imageBase64 ?? "");
  const mimeType = String(data?.mimeType ?? "image/jpeg");
  if (!imageBase64) {
    throw new HttpsError("invalid-argument", "No image was sent.");
  }
  if (imageBase64.length > MAX_IMAGE_BASE64_CHARS) {
    throw new HttpsError("invalid-argument", "Image is too large.");
  }
  if (!ALLOWED_MIME_TYPES.has(mimeType)) {
    throw new HttpsError("invalid-argument", `Unsupported image type ${mimeType}.`);
  }
  return { imageBase64, mimeType };
}

/**
 * Sends one chat-completions request to OpenAI and returns the message text, mapping
 * failures to the HttpsError codes the app understands.
 */
async function callOpenAi(body, timeoutMs) {
  let response;
  try {
    response = await fetch("https://api.openai.com/v1/chat/completions", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${OPENAI_API_KEY.value()}`,
      },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(timeoutMs),
    });
  } catch (e) {
    console.warn("OpenAI request failed", e?.message);
    throw new HttpsError("unavailable", "The AI service did not respond.");
  }
  // 429 covers both OpenAI rate limits and billing/quota exhaustion — the same "wait and
  // retry" situation for the user.
  if (response.status === 429) {
    throw new HttpsError("resource-exhausted", "AI rate limit or quota reached.");
  }
  if (!response.ok) {
    const detail = (await response.text().catch(() => "")).slice(0, 300);
    console.warn(`OpenAI HTTP ${response.status}: ${detail}`);
    if (response.status >= 500) {
      throw new HttpsError("unavailable", `AI service error (HTTP ${response.status}).`);
    }
    // 4xx here means OUR request or key is wrong — never the caller's fault, so don't echo
    // OpenAI's error text (it can mention the key's org) back to the app.
    throw new HttpsError("internal", `AI request rejected (HTTP ${response.status}).`);
  }
  const json = await response.json().catch(() => null);
  return json?.choices?.[0]?.message?.content ?? "";
}

/**
 * Turns a floor-plan photo into the model's raw JSON map description.
 *
 * This replaces the app calling OpenAI directly with a key baked into the APK — anyone can
 * unzip an APK and lift a BuildConfig string. Here the key stays in Secret Manager, the
 * caller must be signed in, and each account gets a small daily allowance.
 *
 * Input:  { imageBase64: string, mimeType?: "image/jpeg" | "image/png" | "image/webp" }
 * Output: { content: string }  — the model's JSON text; the app still translates and
 *                                validates it (MapSchemaTranslator) before installing.
 * Errors: unauthenticated · invalid-argument · resource-exhausted (our daily cap, or
 *         OpenAI rate limit/billing) · unavailable (OpenAI down or timed out) · internal.
 */
exports.ingestFloorPlan = onCall(
  {
    region: "us-central1",
    cors: true,
    secrets: [OPENAI_API_KEY],
    timeoutSeconds: 120, // vision calls are slow; the app waits 90 s
    memory: "512MiB",
    maxInstances: 5, // hard ceiling on concurrent spend
  },
  async (request) => {
    const uid = request.auth?.uid;
    if (!uid) {
      throw new HttpsError("unauthenticated", "Sign in to read a floor plan.");
    }

    const { imageBase64, mimeType } = readImage(request.data);

    await consumeIngestQuota(uid);

    const body = {
      model: FLOOR_PLAN_MODEL,
      messages: [
        {
          role: "user",
          content: [
            { type: "text", text: FLOOR_PLAN_PROMPT },
            // "high": printed lengths like "3 m" and small labels must survive downscaling.
            { type: "image_url", image_url: { url: `data:${mimeType};base64,${imageBase64}`, detail: "high" } },
          ],
        },
      ],
      // JSON enforced by the API, so a stray sentence can't break parsing.
      response_format: { type: "json_object" },
      temperature: 0.1, // map extraction wants determinism, not creativity
      max_tokens: MAX_COMPLETION_TOKENS,
    };

    const content = await callOpenAi(body, 100_000);
    return { content: toImageFrame(content) };
  }
);

// ── Scene description ───────────────────────────────────────────────────────────────────

/**
 * Per-user ceiling on scene descriptions per UTC day. Far above real use (someone asking
 * "what's in front of me" every few minutes all day), low enough that a leaked or scripted
 * account can't run up the OpenAI bill.
 */
const DAILY_SCENE_LIMIT = 150;

/**
 * The scene prompt. Server-side for the same reason as the floor-plan one: this endpoint
 * can only ever describe a scene for a blind user, never act as a general OpenAI proxy.
 *
 * The rear camera points where the user faces, so the image's left and right ARE the
 * user's left and right.
 */
const SCENE_PROMPT = `You are the eyes of a blind person. They are holding their phone camera in front of them and asked what is in front of them. Describe the scene to them in 2 to 4 short spoken sentences of plain English. No lists, no markdown.
Start with what kind of place this is (for example a busy road, an office corridor, a kitchen, a shop counter).
Then say what is directly ahead and roughly how far (in steps or meters), then what is on their left and on their right.
Mention people: how many, roughly where, and what they are doing. Never guess anyone's identity, age, ethnicity or other personal traits.
Always mention anything that matters for walking safely: steps, stairs, kerbs, vehicles, open doors, poles, obstacles, wet floors, traffic signals.
If important text is clearly readable (a shop name, a room sign, a warning), say it briefly.
Speak directly to them: "ahead of you", "on your left". Never say "the image" or "the photo".
If the picture is too dark or blurry to tell, say so and suggest holding the phone steady at chest height.`;

/**
 * "Read this", done the way a sighted helper would: the text that matters, in reading order,
 * rather than raw OCR fragments ("Amu. GOLD. MILICY MILK … aresz. Sout So" — field log).
 */
const READ_PROMPT = `A blind person is pointing their phone camera at something and asked you to read it to them. Say the text that matters as one short spoken passage of plain English, at most six sentences. No lists, no markdown.
For a product or package: say the brand, the product, and key details that are visible, such as variant, size or weight, expiry or best-before date, and price.
For a sign, notice, screen, menu or document: read the main text in natural reading order. For a long document, read the heading and the first few lines, then say roughly how much more text there is.
Join words that are split across lines, but never invent text you cannot actually see. If part of it is unreadable, say so.
If the text is in Hindi or another language, say what it says in English and mention the original language.
If there is no readable text, say so and suggest moving the phone closer or into better light.
Do not describe the surroundings unless it helps identify what is being read. Never say "the image" or "the photo".`;

/**
 * Describes what the phone camera sees, for "what scene is in front of me".
 *
 * Input:  { imageBase64: string, mimeType?: "image/jpeg" | "image/png" | "image/webp" }
 * Output: { description: string }
 * Errors: unauthenticated · invalid-argument · resource-exhausted · unavailable · internal.
 */
exports.describeScene = onCall(
  {
    region: "us-central1",
    cors: true,
    secrets: [OPENAI_API_KEY],
    timeoutSeconds: 45, // the app waits 30 s; a blind user standing still won't wait longer
    memory: "256MiB",
    maxInstances: 10,
    // Set to 1 to keep one instance warm: a cold start adds 2-4 s to the first "what's in
    // front of me" after a quiet spell. Costs a small idle fee, so it's off until the
    // project owner opts in (deploying it needs `firebase deploy --force`).
    minInstances: 0,
  },
  async (request) => {
    const uid = request.auth?.uid;
    if (!uid) {
      throw new HttpsError("unauthenticated", "Sign in to describe a scene.");
    }
    const { imageBase64, mimeType } = readImage(request.data);
    // "read" = read the text on what the camera sees; anything else = describe the scene.
    const reading = String(request.data?.mode ?? "") === "read";

    // The quota transaction and the model call run side by side: the quota write is a
    // Firestore round trip that would otherwise sit in front of every description. If the
    // quota turns out to be spent, the description is discarded and the error is thrown.
    const quota = consumeDailyQuota("scene_quota", uid, DAILY_SCENE_LIMIT, "scene description");
    const describe = callOpenAi(
      {
        model: VISION_MODEL,
        messages: [
          {
            role: "user",
            content: [
              { type: "text", text: reading ? READ_PROMPT : SCENE_PROMPT },
              {
                type: "image_url",
                // "low" = the model reads a 512 px version: far fewer image tokens, so a
                // much faster reply. Scene layout survives; fine print is READ_TEXT's job.
                // Text needs the full-resolution read; a scene does fine at "low".
                image_url: { url: `data:${mimeType};base64,${imageBase64}`, detail: reading ? "high" : "low" },
              },
            ],
          },
        ],
        temperature: reading ? 0.1 : 0.3, // reading wants fidelity, not phrasing
        max_tokens: reading ? 300 : 180, // fewer tokens to generate = sooner answer
      },
      35_000
    );
    const [, description] = await Promise.all([quota, describe]);
    return { description };
  }
);

// ── General assistant ───────────────────────────────────────────────────────────────────

/** Per-user ceiling on assistant questions per UTC day. */
const DAILY_ASSISTANT_LIMIT = 200;
const MAX_QUESTION_CHARS = 500;
const MAX_HISTORY_TURNS = 6;
const MAX_HISTORY_CHARS = 600;

/**
 * Server-owned instructions, for the same reason as the other prompts: this endpoint can
 * only ever be a spoken assistant for Drishya's users, never a general proxy.
 */
function assistantInstructions() {
  const today = new Date().toLocaleDateString("en-IN", {
    timeZone: "Asia/Kolkata", weekday: "long", year: "numeric", month: "long", day: "numeric",
  });
  return `You are Drishya, a friendly voice assistant for a blind or low-vision person in India. Today is ${today}.
Your answer is spoken aloud by text-to-speech, so: answer in 1 to 3 short sentences of plain, simple English. No lists, no markdown, no links, no emojis, no reading out URLs or sources.
For news, weather, sports scores, prices, schedules or anything that depends on today's date, use web search, and mention the date or time the information is from. For general knowledge, explanations, advice and conversation, answer directly without searching.
Never invent facts. If you are not sure, say so briefly.
If someone describes an emergency or danger, tell them to call 112 right away.
If asked to navigate, read text, or describe what is in front of them, tell them to say "Hey Jarvis, take me to...", "Hey Jarvis, read this" or "Hey Jarvis, what's in front of me".`;
}

/** Calls the OpenAI Responses API and returns the assistant's output text. */
async function callOpenAiResponses(body, timeoutMs) {
  let response;
  try {
    response = await fetch("https://api.openai.com/v1/responses", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${OPENAI_API_KEY.value()}`,
      },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(timeoutMs),
    });
  } catch (e) {
    console.warn("OpenAI request failed", e?.message);
    throw new HttpsError("unavailable", "The AI service did not respond.");
  }
  if (response.status === 429) {
    throw new HttpsError("resource-exhausted", "AI rate limit or quota reached.");
  }
  if (!response.ok) {
    const detail = (await response.text().catch(() => "")).slice(0, 300);
    console.warn(`OpenAI HTTP ${response.status}: ${detail}`);
    if (response.status >= 500) {
      throw new HttpsError("unavailable", `AI service error (HTTP ${response.status}).`);
    }
    throw new HttpsError("internal", `AI request rejected (HTTP ${response.status}).`);
  }
  const json = await response.json().catch(() => null);
  const parts = [];
  for (const item of json?.output ?? []) {
    if (item.type !== "message") continue;
    for (const c of item.content ?? []) {
      if (c.type === "output_text" && c.text) parts.push(c.text);
    }
  }
  return parts.join(" ").trim();
}

/**
 * Answers a spoken general question ("what's the news today", "explain diabetes").
 *
 * Input:  { question: string, history?: [{ role: "user"|"assistant", text: string }] }
 * Output: { answer: string }
 */
exports.askAssistant = onCall(
  {
    region: "us-central1",
    cors: true,
    secrets: [OPENAI_API_KEY],
    timeoutSeconds: 45,
    memory: "256MiB",
    maxInstances: 10,
  },
  async (request) => {
    const uid = request.auth?.uid;
    if (!uid) {
      throw new HttpsError("unauthenticated", "Sign in to ask a question.");
    }
    const question = String(request.data?.question ?? "").trim().slice(0, MAX_QUESTION_CHARS);
    if (!question) {
      throw new HttpsError("invalid-argument", "No question was asked.");
    }
    const rawHistory = Array.isArray(request.data?.history) ? request.data.history : [];
    const history = rawHistory
      .slice(-MAX_HISTORY_TURNS)
      .filter((t) => t && (t.role === "user" || t.role === "assistant") && t.text)
      .map((t) => ({ role: t.role, content: String(t.text).slice(0, MAX_HISTORY_CHARS) }));

    // Quota and model in parallel, as for scenes: the Firestore write shouldn't add latency.
    const quota = consumeDailyQuota("assistant_quota", uid, DAILY_ASSISTANT_LIMIT, "question");
    const ask = callOpenAiResponses(
      {
        model: VISION_MODEL,
        instructions: assistantInstructions(),
        input: [...history, { role: "user", content: question }],
        // The model decides when to search: news and live facts do, general knowledge
        // doesn't — which keeps ordinary answers to a couple of seconds.
        tools: [{ type: "web_search", user_location: { type: "approximate", country: "IN" } }],
        max_output_tokens: 220,
        temperature: 0.4,
      },
      40_000
    );
    const [, answer] = await Promise.all([quota, ask]);
    return { answer };
  }
);
