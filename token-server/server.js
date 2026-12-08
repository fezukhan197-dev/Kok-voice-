const express = require('express');
const admin = require('firebase-admin');
const { getFirestore } = require('firebase-admin/firestore');
const { RtcTokenBuilder, RtcRole } = require('agora-token');

const PORT = parseInt(process.env.PORT || '8080', 10);
const AGORA_APP_ID = (process.env.AGORA_APP_ID || '').trim();
const AGORA_APP_CERTIFICATE = (process.env.AGORA_APP_CERTIFICATE || '').trim();
const FIREBASE_PROJECT_ID = (process.env.FIREBASE_PROJECT_ID || 'gen-lang-client-0993157698').trim();
const FIRESTORE_DATABASE_ID = (
  process.env.FIRESTORE_DATABASE_ID || 'ai-studio-android-kokvoice-8444c86e-d95e-4c56-9492-6e53b9e565dd'
).trim();
const TOKEN_TTL_SECONDS = Math.min(Math.max(parseInt(process.env.TOKEN_TTL_SECONDS || '3600', 10), 300), 86400);

if (!admin.apps.length) {
  admin.initializeApp({
    projectId: FIREBASE_PROJECT_ID || undefined,
  });
}

const firestore = getFirestore(admin.app(), FIRESTORE_DATABASE_ID);
const app = express();
app.use(express.json({ limit: '16kb' }));

app.get('/health', (_req, res) => {
  res.json({
    ok: true,
    configured: Boolean(AGORA_APP_ID && AGORA_APP_CERTIFICATE),
    databaseId: FIRESTORE_DATABASE_ID,
  });
});

app.post('/api/voice/token', async (req, res) => {
  try {
    if (!AGORA_APP_ID || !AGORA_APP_CERTIFICATE) {
      return res.status(503).json({
        error: 'Voice server is missing AGORA_APP_ID or AGORA_APP_CERTIFICATE.',
      });
    }

    const authHeader = req.headers.authorization || '';
    const match = authHeader.match(/^Bearer\s+(.+)$/i);
    if (!match) {
      return res.status(401).json({ error: 'Missing Authorization Bearer Firebase ID token.' });
    }

    const decoded = await admin.auth().verifyIdToken(match[1], true);
    const uid = decoded.uid;

    const roomId = typeof req.body?.roomId === 'string' ? req.body.roomId.trim() : '';
    if (!/^[a-zA-Z0-9_-]{3,128}$/.test(roomId)) {
      return res.status(400).json({ error: 'Invalid roomId.' });
    }

    const roomRef = firestore.collection('rooms').doc(roomId);
    const [roomSnap, memberSnap] = await Promise.all([
      roomRef.get(),
      roomRef.collection('members').doc(uid).get(),
    ]);

    if (!roomSnap.exists || roomSnap.get('status') !== 'LIVE') {
      return res.status(404).json({ error: 'Voice room is closed or does not exist.' });
    }

    if (!memberSnap.exists && roomSnap.get('ownerId') !== uid) {
      return res.status(403).json({ error: 'Join the room in Firestore before requesting voice audio.' });
    }

    const nowSec = Math.floor(Date.now() / 1000);
    const privilegeExpiredTs = nowSec + TOKEN_TTL_SECONDS;

    const token = RtcTokenBuilder.buildTokenWithUserAccount(
      AGORA_APP_ID,
      AGORA_APP_CERTIFICATE,
      roomId,
      uid,
      RtcRole.PUBLISHER,
      TOKEN_TTL_SECONDS,
      privilegeExpiredTs
    );

    return res.json({
      token,
      appId: AGORA_APP_ID,
      roomId,
      userAccount: uid,
      expiresInSeconds: TOKEN_TTL_SECONDS,
    });
  } catch (err) {
    console.error('Token issuance error:', err?.message || err);
    return res.status(401).json({ error: 'Invalid or expired Firebase authentication.' });
  }
});

app.listen(PORT, () => {
  console.log(`KOK Voice Token Server listening on port ${PORT}`);
});
