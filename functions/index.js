const { onCall, HttpsError } = require("firebase-functions/v2/https");
const { initializeApp } = require("firebase-admin/app");
const { getFirestore } = require("firebase-admin/firestore");

initializeApp();
const db = getFirestore();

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
