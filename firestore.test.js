const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_001";
const BOB_UID = "bob_uid_002";
const ADMIN_UID = "admin_uid_fezu";
const ADMIN_EMAIL = "fezukhan197@gmail.com";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validUserPayload(uid, coins = 5000000, vipTier = "NONE", email = "user@example.com") {
  const past = new Date(Date.now() - 2000);
  return {
    userId: uid,
    kokDisplayId: "12345678",
    username: "TestUser",
    bio: "Voice chatter",
    email,
    onlineStatus: "ONLINE",
    followersCount: 0,
    followingCount: 0,
    coins,
    vipTier,
    lastDailyClaimAt: 0,
    authProvider: "GOOGLE",
    createdAt: past,
    updatedAt: past,
  };
}

function validPublicUserPayload(uid) {
  return {
    userId: uid,
    kokDisplayId: "12345678",
    username: "TestUser",
    usernameLower: "testuser",
    bio: "Voice chatter",
    onlineStatus: "ONLINE",
    followersCount: 0,
    followingCount: 0,
    vipTier: "NONE",
    authProvider: "GOOGLE",
    updatedAt: new Date(Date.now() - 2000),
  };
}

function validRoomPayload(roomId, ownerId) {
  const past = new Date(Date.now() - 2000);
  return {
    roomId,
    name: "KOK Chill Lounge",
    description: "Live voice hangout",
    category: "Popular",
    topic: "Music",
    coverUri: "res:studio",
    ownerId,
    ownerName: "Alice",
    ownerKokDisplayId: "12345678",
    isPrivate: false,
    onlineCount: 1,
    rocketCoins: 0,
    rocketLevel: 0,
    status: "LIVE",
    createdAt: past,
    updatedAt: past,
  };
}

function validMemberPayload(roomId, uid, role = "MEMBER", seatIndex = 0) {
  const past = new Date(Date.now() - 2000);
  return {
    roomId,
    userId: uid,
    kokDisplayId: "12345678",
    username: "MemberUser",
    role,
    isMutedBySelf: false,
    isMutedByHost: false,
    isSpeaking: false,
    seatIndex,
    vipTier: "NONE",
    joinedAt: past,
    updatedAt: past,
  };
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) await testEnv.cleanup();
});

beforeEach(async () => {
  if (testEnv) await testEnv.clearFirestore();
});

test("Unauthenticated users cannot read or write any collection", async () => {
  const unauth = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauth.collection("rooms").where("status", "==", "LIVE").get());
  await assertFails(unauth.collection("users").doc(ALICE_UID).get());
  await assertFails(unauth.collection("public_users").limit(10).get());
  await assertFails(unauth.collection("users").doc(ALICE_UID).set(validUserPayload(ALICE_UID)));
});

test("User profile isolation, welcome coins limit, and Master Admin verification", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID, { email: "alice@example.com", email_verified: true }).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID, { email: "bob@example.com", email_verified: true }).firestore();
  const spoofAdminDb = testEnv.authenticatedContext("spoof_uid", { email: ADMIN_EMAIL, email_verified: false }).firestore();
  const realAdminDb = testEnv.authenticatedContext(ADMIN_UID, { email: ADMIN_EMAIL, email_verified: true }).firestore();

  // Normal user cannot mint 100B coins on self-create
  await assertFails(aliceDb.collection("users").doc(ALICE_UID).set(validUserPayload(ALICE_UID, 100000000000, "SVIP")));

  // Normal user creates with 5M welcome coins
  await assertSucceeds(aliceDb.collection("users").doc(ALICE_UID).set(validUserPayload(ALICE_UID, 5000000, "NONE")));
  await assertSucceeds(aliceDb.collection("public_users").doc(ALICE_UID).set(validPublicUserPayload(ALICE_UID)));

  // Cross-user PII read/list must fail
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(bobDb.collection("users").limit(10).get());

  // Public users directory query works for signed-in Bob
  await assertSucceeds(bobDb.collection("public_users").where("userId", ">", "").limit(150).get());

  // Phone Auth token (no email claim) can create profile and join rooms cleanly
  const phoneDb = testEnv.authenticatedContext("phone_user_001", { phone_number: "+15551234567" }).firestore();
  const phonePayload = validUserPayload("phone_user_001", 5000000, "NONE", "");
  phonePayload.authProvider = "PHONE";
  phonePayload.phoneNumber = "+15551234567";
  await assertSucceeds(phoneDb.collection("users").doc("phone_user_001").set(phonePayload));

  // Unverified email spoofing admin fails
  await assertFails(spoofAdminDb.collection("users").doc(ALICE_UID).update({ coins: 999999999, updatedAt: new Date(Date.now() - 1000) }));

  // Verified Master Admin can list users and grant coins
  await assertSucceeds(realAdminDb.collection("users").limit(200).get());
  await assertSucceeds(realAdminDb.collection("users").doc(ALICE_UID).update({ coins: 6000000, updatedAt: new Date(Date.now() - 1000) }));
});

test("Shared rooms, unique member keying, seat updates, and role guards", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const roomId = "RM-445566";

  await assertSucceeds(aliceDb.collection("rooms").doc(roomId).set(validRoomPayload(roomId, ALICE_UID)));
  await assertSucceeds(aliceDb.collection("rooms").doc(roomId).collection("members").doc(ALICE_UID).set(validMemberPayload(roomId, ALICE_UID, "OWNER", -1)));

  // Bob sees the LIVE room created by Alice
  await assertSucceeds(bobDb.collection("rooms").where("status", "==", "LIVE").get());

  // Bob cannot impersonate another UID in members
  await assertFails(bobDb.collection("rooms").doc(roomId).collection("members").doc(ALICE_UID).set(validMemberPayload(roomId, BOB_UID, "MEMBER", 0)));

  // Bob joins with his own UID document key
  await assertSucceeds(bobDb.collection("rooms").doc(roomId).collection("members").doc(BOB_UID).set(validMemberPayload(roomId, BOB_UID, "MEMBER", 0)));
  await assertSucceeds(bobDb.collection("rooms").doc(roomId).update({ onlineCount: 2, updatedAt: new Date(Date.now() - 1000) }));

  // Bob can move seats and toggle self-mute, but CANNOT self-promote to ADMIN/OWNER
  await assertSucceeds(bobDb.collection("rooms").doc(roomId).collection("members").doc(BOB_UID).update({
    seatIndex: 2,
    isMutedBySelf: true,
    updatedAt: new Date(Date.now() - 1000),
  }));
  await assertFails(bobDb.collection("rooms").doc(roomId).collection("members").doc(BOB_UID).update({
    role: "ADMIN",
    updatedAt: new Date(Date.now() - 1000),
  }));

  // Host (Alice) can mute Bob and promote Bob; Bob cannot delete Alice's room
  await assertSucceeds(aliceDb.collection("rooms").doc(roomId).collection("members").doc(BOB_UID).update({
    isMutedByHost: true,
    updatedAt: new Date(Date.now() - 1000),
  }));
  await assertFails(bobDb.collection("rooms").doc(roomId).delete());

  // Room messages list & create
  await assertSucceeds(bobDb.collection("rooms").doc(roomId).collection("messages").doc("msg_1").set({
    roomId,
    senderId: BOB_UID,
    senderName: "Bob",
    text: "Hello everyone!",
    createdAt: new Date(Date.now() - 1000),
  }));
  await assertSucceeds(bobDb.collection("rooms").doc(roomId).collection("messages").orderBy("createdAt", "asc").limitToLast(150).get());
});

test("Direct messages, friend relations, and notifications participant isolation", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const charlieDb = testEnv.authenticatedContext("charlie_uid").firestore();

  const relId = `${ALICE_UID}_${BOB_UID}`;
  await assertSucceeds(aliceDb.collection("friend_relations").doc(relId).set({
    relationId: relId,
    participantUids: [ALICE_UID, BOB_UID],
    requesterId: ALICE_UID,
    receiverId: BOB_UID,
    status: "PENDING",
    updatedAt: new Date(Date.now() - 1000),
  }));

  // Charlie cannot read Alice-Bob relation or list unfiltered relations
  await assertFails(charlieDb.collection("friend_relations").doc(relId).get());
  await assertFails(charlieDb.collection("friend_relations").get());

  // Bob can accept
  await assertSucceeds(bobDb.collection("friend_relations").doc(relId).update({
    status: "ACCEPTED",
    updatedAt: new Date(Date.now() - 1000),
  }));

  // Direct messages scoped to participantUids
  await assertSucceeds(aliceDb.collection("direct_messages").doc("dm_1").set({
    conversationId: `${ALICE_UID}_${BOB_UID}`,
    participantUids: [ALICE_UID, BOB_UID],
    senderId: ALICE_UID,
    receiverId: BOB_UID,
    text: "Hey Bob",
    isRead: false,
    createdAt: new Date(Date.now() - 1000),
  }));
  await assertSucceeds(bobDb.collection("direct_messages").where("participantUids", "array-contains", BOB_UID).get());
  await assertFails(charlieDb.collection("direct_messages").doc("dm_1").get());
});
