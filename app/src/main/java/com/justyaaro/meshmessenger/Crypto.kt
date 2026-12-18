package com.justyaaro.meshmessenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption for Mesh Messenger.
 *
 * Identity: each install generates a long-term EC P-256 keypair. The
 * private key lives in the Android Keystore (hardware-backed where
 * supported) and never leaves the phone; a software-key fallback in
 * vault-encrypted app-private storage covers devices without Keystore
 * EC agreement. The public key is shared in profile packets and QR
 * codes.
 *
 * Pairwise encryption, two forms:
 * - Legacy (peer has not advertised an ephemeral key, e.g. an older
 *   version): ECDH(long-term, long-term) -> HKDF-SHA256 -> AES-256-GCM.
 *   Also used for typing/ack/read payloads, whose content is trivial
 *   and which would otherwise burn ratchet counters at radio speed.
 * - Ratcheted v2 (message-bearing payloads to a v2 peer): each phone
 *   keeps a rotating ephemeral EC keypair (epoch, ~7 days, previous
 *   epoch kept ~7 more days so carried messages still decrypt). The
 *   epoch root secret mixes four ECDH outputs — long/long, eph/eph,
 *   long/their-eph, eph/their-long (X3DH-style binding, so a relay
 *   substituting an ephemeral key in a plaintext profile packet still
 *   cannot compute the root). From the root, each direction gets an
 *   independent symmetric hash chain: every payload uses a fresh
 *   message key, the chain hashes forward, old keys are deleted, and
 *   skipped keys for out-of-order arrivals are kept bounded
 *   (Ratchet.MAX_SKIPPED) and deleted on use. Short payloads are
 *   padded to a 128-byte bucket so relays learn a size bucket, not
 *   the exact length.
 *
 * Forward secrecy, honestly: a past payload stays protected even if
 * both long-term keys are later extracted, PROVIDED the chain has
 * advanced past it (old message/chain keys deleted, skipped key used
 * or evicted) AND both sides' ephemeral private keys for its epoch
 * have been rotated away and deleted. Until that epoch deletion, a
 * full device compromise can still recompute the epoch root. After
 * both sides rotate past a compromise, new epochs heal against a
 * passive attacker holding the long-term keys (the eph/eph term is
 * unknown to them); an active attacker substituting keys is still
 * only caught by comparing safety numbers. There is no per-message
 * DH ratchet, so healing happens at epoch rotation, not per message.
 *
 * Groups: a random 256-bit group key distributed inside pairwise
 * encryption, rotated when a member is removed. When every member
 * advertises group-v2, each group payload additionally derives a
 * per-sender, per-counter key from the group key (key separation —
 * the group key itself never directly encrypts two payloads). That
 * is NOT forward secrecy against a member/group-key compromise: any
 * holder of the group key can re-derive past group message keys.
 * Real group forward secrecy would need sender-key distribution and
 * rotation to possibly-offline members; deferred rather than faked.
 *
 * Metadata: relay phones see sender/recipient Mesh IDs, timing and
 * size bucket; profile packets (name, about, public + ephemeral
 * keys) are plaintext bootstrap. Sealed sender is deferred — see
 * README for why it would break relay/dedup/carry routing as built.
 */
object Crypto {

    private const val KEYSTORE_ALIAS = "mesh_identity_ec"
    private const val PREFS = "mesh_crypto"
    private const val RATCHET_PREFS = "mesh_ratchet"
    private const val KEY_SOFTWARE_PRIVATE = "software_private_b64"
    private const val KEY_SOFTWARE_PUBLIC = "software_public_b64"
    private const val KEY_SIGN_PRIVATE = "sign_private_b64"
    private const val KEY_SIGN_PUBLIC = "sign_public_b64"
    private const val INFO = "mesh-messenger-e2e-v1"
    private const val RATCHET_INFO = "mesh-messenger-ratchet-v2"

    /** Capabilities advertised in profile packets. */
    const val CAPS = "r2,g2,m3"

    private const val EPH_ROTATE_MS = 7L * 24 * 60 * 60 * 1000
    private const val EPH_GRACE_MS = 7L * 24 * 60 * 60 * 1000
    private const val STATE_KEEP_MS = 30L * 24 * 60 * 60 * 1000
    private const val PAD_MAX_PLAIN = 384

    enum class DecryptStatus {
        SUCCESS,
        /** Counter already consumed and key deleted: a replay/duplicate. */
        DUPLICATE,
        /** Sender epoch unknown: ask them for a fresh profile. */
        NEED_THEIR_PROFILE,
        /** Our epoch they used is gone: send them our fresh profile. */
        SEND_MY_PROFILE,
        FAILED
    }

    data class DecryptResult(val status: DecryptStatus, val inner: String? = null)

    // ------------------------------------------------------------ identity

    /** Base64 X.509 public key for this install, generating keys if needed. */
    @Synchronized
    fun myPublicKeyB64(context: Context): String {
        // A software fallback identity, once created, IS the identity:
        // keep using it even if Keystore EC later starts working, or
        // contacts would see a spurious key change.
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        LocalVault.getString(prefs, PREFS, KEY_SOFTWARE_PUBLIC, null)
            ?.let { return it }
        keystorePublicKey()?.let { return b64(it.encoded) }
        val pair = generateSoftwareKeyPair()
        LocalVault.putString(
            prefs, PREFS, KEY_SOFTWARE_PRIVATE, b64(pair.private.encoded), commit = true
        )
        LocalVault.putString(
            prefs, PREFS, KEY_SOFTWARE_PUBLIC, b64(pair.public.encoded), commit = true
        )
        return b64(pair.public.encoded)
    }

    private fun keystorePublicKey(): PublicKey? {
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!ks.containsAlias(KEYSTORE_ALIAS)) {
                generateKeystoreKeyPair(KEYSTORE_ALIAS)
            }
            ks.getCertificate(KEYSTORE_ALIAS)?.publicKey
        } catch (e: Exception) {
            null
        }
    }

    private fun generateKeystoreKeyPair(alias: String): PublicKey? {
        val generator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore"
        )
        val spec = KeyGenParameterSpec.Builder(
            alias, KeyProperties.PURPOSE_AGREE_KEY
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        generator.initialize(spec)
        return generator.generateKeyPair().public
    }

    private fun myPrivateKey(context: Context): PrivateKey? {
        try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(KEYSTORE_ALIAS, null) as? PrivateKey)?.let { return it }
        } catch (e: Exception) {
            // fall through to software key
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encoded = LocalVault.getString(prefs, PREFS, KEY_SOFTWARE_PRIVATE, null)
            ?: return null
        return try {
            KeyFactory.getInstance("EC")
                .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(unb64(encoded)))
        } catch (e: Exception) {
            null
        }
    }

    private fun generateSoftwareKeyPair(): java.security.KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        return generator.generateKeyPair()
    }

    // ------------------------------------------------- channel signing

    /**
     * Channel signing keypair (Phase 3). Separate from the identity
     * key because the Keystore identity key is agreement-only and
     * cannot sign. Software EC P-256, private key vault-encrypted at
     * rest like the software identity fallback. Generated lazily the
     * first time the user creates/posts to their own channel.
     */
    @Synchronized
    fun mySigningPublicB64(context: Context): String {
        ensureSigningKey(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return LocalVault.getString(prefs, PREFS, KEY_SIGN_PUBLIC, "") ?: ""
    }

    /** Signs [data] with the channel signing key; null on failure. */
    @Synchronized
    fun signChannelData(context: Context, data: String): String? {
        ensureSigningKey(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val privateB64 = LocalVault.getString(
            prefs, PREFS, KEY_SIGN_PRIVATE, null
        ) ?: return null
        // Stored form is standard base64 (java.util), matching
        // ChannelSigning; Android Base64 output is the same alphabet.
        return ChannelSigning.sign(privateB64, data)
    }

    private fun ensureSigningKey(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!LocalVault.getString(prefs, PREFS, KEY_SIGN_PRIVATE, null)
                .isNullOrBlank()
        ) return
        val pair = generateSoftwareKeyPair()
        LocalVault.putString(
            prefs, PREFS, KEY_SIGN_PRIVATE, b64(pair.private.encoded),
            commit = true
        )
        LocalVault.putString(
            prefs, PREFS, KEY_SIGN_PUBLIC, b64(pair.public.encoded),
            commit = true
        )
    }

    // ------------------------------------------------------- backup keys

    /**
     * Software identity/signing keys for encrypted backup export.
     * A Keystore identity private key is non-exportable by design and
     * is NOT in here: restoring such a backup keeps the Mesh ID but
     * the phone generates a fresh identity key, so contacts see the
     * usual key-change warning (see Backup/README). Returns
     * (softwarePrivate, softwarePublic, signPrivate, signPublic),
     * each "" when absent. Only call from the backup export path.
     */
    @Synchronized
    fun exportableKeys(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return listOf(
            KEY_SOFTWARE_PRIVATE, KEY_SOFTWARE_PUBLIC,
            KEY_SIGN_PRIVATE, KEY_SIGN_PUBLIC
        ).map { LocalVault.getString(prefs, PREFS, it, "") ?: "" }
    }

    /**
     * Restores exportable keys from a backup. Empty values remove the
     * local key so a restored identity never silently keeps the
     * previous phone's software key under a different Mesh ID.
     */
    @Synchronized
    fun restoreExportableKeys(context: Context, keys: List<String>) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val names = listOf(
            KEY_SOFTWARE_PRIVATE, KEY_SOFTWARE_PUBLIC,
            KEY_SIGN_PRIVATE, KEY_SIGN_PUBLIC
        )
        names.forEachIndexed { index, name ->
            val value = keys.getOrNull(index) ?: ""
            if (value.isBlank()) {
                LocalVault.remove(prefs, PREFS, name)
            } else {
                LocalVault.putString(prefs, PREFS, name, value, commit = true)
            }
        }
    }


    /** True when we hold [contactId]'s public key, so E2E is possible. */
    fun hasKeyFor(context: Context, contactId: String): Boolean =
        Store.contact(context, contactId)?.pubKey?.isNotBlank() == true

    // ------------------------------------------------------------- ephemeral

    /**
     * Current ephemeral epoch id + public key for profile packets.
     * Rotates first when the current epoch is older than ~7 days.
     */
    @Synchronized
    fun myEphemeral(context: Context): Pair<String, String> =
        ensureEphemeral(context, allowRotate = true)

    /**
     * Rotates the ephemeral epoch when due (or [force]d from settings).
     * Returns true when a rotation happened, so the caller can
     * broadcast a fresh profile. The previous epoch's private key is
     * kept for a grace period, then deleted — that deletion is what
     * completes forward secrecy for the old epoch.
     */
    @Synchronized
    fun rotateEphemeralIfNeeded(context: Context, force: Boolean = false): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prunePreviousEphemeral(context)
        val epoch = prefs.getString("eph_cur_epoch", "") ?: ""
        if (epoch.isBlank()) {
            ensureEphemeral(context, allowRotate = false)
            return false
        }
        val created = prefs.getLong("eph_cur_created", 0L)
        if (!force && System.currentTimeMillis() - created < EPH_ROTATE_MS) {
            return false
        }
        // Current becomes previous (grace), old previous is deleted.
        deleteEphemeral(context, prefs.getString("eph_prev_epoch", "") ?: "")
        prefs.edit()
            .putString("eph_prev_epoch", epoch)
            .putString("eph_prev_pub", prefs.getString("eph_cur_pub", "") ?: "")
            .putLong("eph_prev_rotated", System.currentTimeMillis())
            .remove("eph_cur_epoch")
            .remove("eph_cur_pub")
            .remove("eph_cur_created")
            .commit()
        ensureEphemeral(context, allowRotate = false)
        return true
    }

    @Synchronized
    private fun ensureEphemeral(
        context: Context, allowRotate: Boolean
    ): Pair<String, String> {
        if (allowRotate) rotateEphemeralIfNeeded(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val epoch = prefs.getString("eph_cur_epoch", "") ?: ""
        val pub = prefs.getString("eph_cur_pub", "") ?: ""
        if (epoch.isNotBlank() && pub.isNotBlank()) return epoch to pub
        val newEpoch = newEpochId(context)
        val newPub = generateEphemeral(context, newEpoch)
        prefs.edit()
            .putString("eph_cur_epoch", newEpoch)
            .putString("eph_cur_pub", newPub)
            .putLong("eph_cur_created", System.currentTimeMillis())
            .commit()
        return newEpoch to newPub
    }

    private fun newEpochId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val taken = setOf(
            prefs.getString("eph_cur_epoch", "") ?: "",
            prefs.getString("eph_prev_epoch", "") ?: ""
        )
        val random = SecureRandom()
        while (true) {
            val bytes = ByteArray(4)
            random.nextBytes(bytes)
            val id = bytes.joinToString("") { "%02x".format(it) }
            if (id !in taken) return id
        }
    }

    /** Generates an ephemeral keypair; returns its public key, base64. */
    private fun generateEphemeral(context: Context, epoch: String): String {
        try {
            generateKeystoreKeyPair("mesh_eph_$epoch")?.let { return b64(it.encoded) }
        } catch (e: Exception) {
            // fall through to software key
        }
        val pair = generateSoftwareKeyPair()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        LocalVault.putString(
            prefs, PREFS, "eph_priv_$epoch", b64(pair.private.encoded), commit = true
        )
        return b64(pair.public.encoded)
    }

    private fun ephemeralPrivate(context: Context, epoch: String): PrivateKey? {
        if (epoch.isBlank()) return null
        try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey("mesh_eph_$epoch", null) as? PrivateKey)?.let { return it }
        } catch (e: Exception) {
            // fall through to software key
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encoded = LocalVault.getString(prefs, PREFS, "eph_priv_$epoch", null)
            ?: return null
        return try {
            KeyFactory.getInstance("EC")
                .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(unb64(encoded)))
        } catch (e: Exception) {
            null
        }
    }

    private fun prunePreviousEphemeral(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prevEpoch = prefs.getString("eph_prev_epoch", "") ?: ""
        if (prevEpoch.isBlank()) return
        val rotated = prefs.getLong("eph_prev_rotated", 0L)
        if (System.currentTimeMillis() - rotated < EPH_GRACE_MS) return
        deleteEphemeral(context, prevEpoch)
        prefs.edit()
            .remove("eph_prev_epoch")
            .remove("eph_prev_pub")
            .remove("eph_prev_rotated")
            .apply()
    }

    private fun deleteEphemeral(context: Context, epoch: String) {
        if (epoch.isBlank()) return
        try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias("mesh_eph_$epoch")) {
                ks.deleteEntry("mesh_eph_$epoch")
            }
        } catch (e: Exception) {
            // best effort
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        LocalVault.remove(prefs, PREFS, "eph_priv_$epoch")
    }

    // -------------------------------------------------------- pairwise E2E

    private fun ecdh(privateKey: PrivateKey, publicKeyB64: String): ByteArray? =
        try {
            val theirKey = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(unb64(publicKeyB64)))
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(privateKey)
            agreement.doPhase(theirKey, true)
            agreement.generateSecret()
        } catch (e: Exception) {
            null
        }

    private fun sharedKey(context: Context, contactId: String): ByteArray? {
        val theirB64 = Store.contact(context, contactId)?.pubKey ?: return null
        if (theirB64.isBlank()) return null
        val secret = ecdh(myPrivateKey(context) ?: return null, theirB64)
            ?: return null
        return Ratchet.hkdfSha256(secret, INFO.toByteArray(Charsets.UTF_8))
    }

    /**
     * Epoch root secret: HKDF over four ECDH outputs in canonical
     * role order — long/long, eph/eph, sender-long/recipient-eph,
     * sender-eph/recipient-long — so both sides concatenate the same
     * bytes even though each computes them with its own privates.
     * (Ordering by "mine/theirs" instead would swap the last two
     * parts between sender and receiver and the roots would differ.)
     */
    private fun epochRoot(
        context: Context, contact: Contact, myEpoch: String,
        iAmSender: Boolean
    ): ByteArray? {
        val myLong = myPrivateKey(context) ?: return null
        val myEph = ephemeralPrivate(context, myEpoch) ?: return null
        val parts = if (iAmSender) {
            listOf(
                ecdh(myLong, contact.pubKey),
                ecdh(myEph, contact.ephPub),
                ecdh(myLong, contact.ephPub),
                ecdh(myEph, contact.pubKey)
            )
        } else {
            listOf(
                ecdh(myLong, contact.pubKey),
                ecdh(myEph, contact.ephPub),
                ecdh(myEph, contact.pubKey),
                ecdh(myLong, contact.ephPub)
            )
        }
        if (parts.any { it == null }) return null
        val ikm = parts.filterNotNull().reduce { acc, part -> acc + part }
        return Ratchet.hkdfSha256(ikm, RATCHET_INFO.toByteArray(Charsets.UTF_8))
    }

    /**
     * Encrypts [plaintext] for a contact and returns the full wire
     * envelope payload, or null when no key is known yet. Ratcheted
     * v2 when [ratchet] and the contact advertised an ephemeral key;
     * legacy static form otherwise (old peers keep working).
     */
    @Synchronized
    fun encryptFor(
        context: Context, contactId: String, plaintext: String,
        ratchet: Boolean = true
    ): String? {
        val contact = Store.contact(context, contactId) ?: return null
        if (contact.pubKey.isBlank()) return null
        if (!ratchet || contact.ephPub.isBlank() || contact.ephEpoch.isBlank()) {
            val key = sharedKey(context, contactId) ?: return null
            return Wire.encrypted(
                aesGcmEncrypt(key, plaintext.toByteArray(Charsets.UTF_8))
            )
        }
        val (myEpoch, _) = ensureEphemeral(context, allowRotate = false)
        val state = loadState(context)
        val entryKey = "s|$contactId|$myEpoch|${contact.ephEpoch}"
        val entry = state.optJSONObject(entryKey) ?: run {
            val root = epochRoot(context, contact, myEpoch, iAmSender = true) ?: return null
            val chain = Ratchet.initialChainKey(
                root, "chain:${Identity.myId(context)}->$contactId"
            )
            JSONObject()
                .put("next", 0L)
                .put("chain", b64(chain))
                .put("skipped", JSONObject())
        }
        val chainKey = try {
            unb64(entry.optString("chain", ""))
        } catch (e: Exception) {
            return null
        }
        if (chainKey.size != 32) return null
        val counter = entry.optLong("next", 0L)
        val cipher = aesGcmEncrypt(
            Ratchet.messageKey(chainKey), encodePlain(plaintext)
        )
        entry.put("next", counter + 1)
        entry.put("chain", b64(Ratchet.nextChainKey(chainKey)))
        entry.put("updated", System.currentTimeMillis())
        state.put(entryKey, entry)
        // Persist the advanced chain BEFORE the ciphertext can go on
        // air: a crash must never reuse a counter/message key.
        if (!saveState(context, state)) return null
        return Wire.encryptedV2(cipher, myEpoch, contact.ephEpoch, counter)
    }

    /** Decrypts a legacy static payload; null on failure / unknown key. */
    fun decryptFrom(context: Context, contactId: String, payloadB64: String): String? {
        val key = sharedKey(context, contactId) ?: return null
        val plain = aesGcmDecrypt(key, payloadB64) ?: return null
        return String(plain, Charsets.UTF_8)
    }

    /**
     * Decrypts an encrypted-envelope payload (legacy or ratcheted v2)
     * from [senderId], given its wire fields. Chain state is only
     * advanced/persisted after a successful decrypt, so a forged or
     * corrupted packet cannot burn the real message's key.
     */
    @Synchronized
    fun decryptEnvelope(
        context: Context, senderId: String, fields: List<String>
    ): DecryptResult {
        if (fields.isEmpty()) return DecryptResult(DecryptStatus.FAILED)
        if (fields.size < 5 || fields[1] != "2") {
            val inner = decryptFrom(context, senderId, fields[0])
            return if (inner != null) {
                DecryptResult(DecryptStatus.SUCCESS, inner)
            } else {
                DecryptResult(DecryptStatus.FAILED)
            }
        }
        val senderEpoch = fields[2]
        val recipientEpoch = fields[3]
        val counter = fields[4].toLongOrNull()
            ?: return DecryptResult(DecryptStatus.FAILED)
        val contact = Store.contact(context, senderId)
            ?: return DecryptResult(DecryptStatus.FAILED)
        if (contact.pubKey.isBlank()) return DecryptResult(DecryptStatus.FAILED)
        if (contact.ephEpoch != senderEpoch || contact.ephPub.isBlank()) {
            return DecryptResult(DecryptStatus.NEED_THEIR_PROFILE)
        }
        if (ephemeralPrivate(context, recipientEpoch) == null) {
            return DecryptResult(DecryptStatus.SEND_MY_PROFILE)
        }
        val state = loadState(context)
        val entryKey = "r|$senderId|$senderEpoch|$recipientEpoch"
        var entry = state.optJSONObject(entryKey)
        if (entry == null) {
            val root = epochRoot(context, contact, recipientEpoch, iAmSender = false)
                ?: return DecryptResult(DecryptStatus.FAILED)
            val chain = Ratchet.initialChainKey(
                root, "chain:$senderId->${Identity.myId(context)}"
            )
            entry = JSONObject()
                .put("next", 0L)
                .put("chain", b64(chain))
                .put("skipped", JSONObject())
        }
        val next = entry.optLong("next", 0L)
        val skipped = entry.optJSONObject("skipped") ?: JSONObject()
        if (counter < next) {
            val skippedKeyB64 = skipped.optString(counter.toString(), "")
            if (skippedKeyB64.isBlank()) {
                // Already decrypted once and the key deleted: replay.
                return DecryptResult(DecryptStatus.DUPLICATE)
            }
            val plain = try {
                aesGcmDecrypt(unb64(skippedKeyB64), fields[0])
            } catch (e: Exception) {
                null
            } ?: return DecryptResult(DecryptStatus.FAILED)
            val inner = decodePlain(plain)
                ?: return DecryptResult(DecryptStatus.FAILED)
            skipped.remove(counter.toString())
            entry.put("skipped", skipped)
            entry.put("updated", System.currentTimeMillis())
            state.put(entryKey, entry)
            saveState(context, state)
            return DecryptResult(DecryptStatus.SUCCESS, inner)
        }
        val chainKey = try {
            unb64(entry.optString("chain", ""))
        } catch (e: Exception) {
            return DecryptResult(DecryptStatus.FAILED)
        }
        if (chainKey.size != 32) return DecryptResult(DecryptStatus.FAILED)
        val advance = Ratchet.advanceTo(chainKey, next, counter)
            ?: return DecryptResult(DecryptStatus.FAILED)
        val plain = aesGcmDecrypt(advance.messageKey, fields[0])
            ?: return DecryptResult(DecryptStatus.FAILED)
        val inner = decodePlain(plain)
            ?: return DecryptResult(DecryptStatus.FAILED)
        for ((skippedCounter, skippedKey) in advance.skipped) {
            skipped.put(skippedCounter.toString(), b64(skippedKey))
        }
        // Bound the skipped-key cache: evict oldest counters first.
        val skippedCounters = mutableListOf<Long>()
        val keys = skipped.keys()
        while (keys.hasNext()) {
            keys.next().toLongOrNull()?.let { skippedCounters.add(it) }
        }
        skippedCounters.sorted()
            .take(maxOf(0, skippedCounters.size - Ratchet.MAX_SKIPPED))
            .forEach { skipped.remove(it.toString()) }
        entry.put("next", counter + 1)
        entry.put("chain", b64(advance.newChainKey))
        entry.put("skipped", skipped)
        entry.put("updated", System.currentTimeMillis())
        state.put(entryKey, entry)
        saveState(context, state)
        return DecryptResult(DecryptStatus.SUCCESS, inner)
    }

    // --------------------------------------------------------- ratchet state

    private fun loadState(context: Context): JSONObject {
        val prefs = context.getSharedPreferences(RATCHET_PREFS, Context.MODE_PRIVATE)
        val raw = LocalVault.getString(prefs, RATCHET_PREFS, "state", "{}") ?: "{}"
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            JSONObject()
        }
    }

    private fun saveState(context: Context, state: JSONObject): Boolean {
        // Prune chains idle for 30+ days: their epochs are long past
        // grace, and keeping chain keys forever would weaken the
        // forward-secrecy deletion story.
        val cutoff = System.currentTimeMillis() - STATE_KEEP_MS
        val keys = state.keys()
        val stale = mutableListOf<String>()
        while (keys.hasNext()) {
            val key = keys.next()
            val updated = state.optJSONObject(key)?.optLong("updated", 0L) ?: 0L
            if (updated in 1 until cutoff) stale.add(key)
        }
        stale.forEach { state.remove(it) }
        val prefs = context.getSharedPreferences(RATCHET_PREFS, Context.MODE_PRIVATE)
        return LocalVault.putString(
            prefs, RATCHET_PREFS, "state", state.toString(), commit = true
        )
    }

    /** Deletes ratchet state for a contact being removed. */
    @Synchronized
    fun forgetContact(context: Context, contactId: String) {
        val state = loadState(context)
        val keys = state.keys()
        val doomed = mutableListOf<String>()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.startsWith("s|$contactId|") || key.startsWith("r|$contactId|")) {
                doomed.add(key)
            }
        }
        if (doomed.isEmpty()) return
        doomed.forEach { state.remove(it) }
        saveState(context, state)
    }

    /** Deletes the group send counter for a group being removed. */
    @Synchronized
    fun forgetGroup(context: Context, groupId: String) {
        val state = loadState(context)
        if (!state.has("g|$groupId")) return
        state.remove("g|$groupId")
        saveState(context, state)
    }

    // ------------------------------------------------------------- groups

    fun newGroupKeyB64(): String {
        val key = ByteArray(32)
        SecureRandom().nextBytes(key)
        return b64(key)
    }

    fun encryptWithGroupKey(groupKeyB64: String, plaintext: String): String? = try {
        aesGcmEncrypt(unb64(groupKeyB64), plaintext.toByteArray(Charsets.UTF_8))
    } catch (e: Exception) {
        null
    }

    fun decryptWithGroupKey(groupKeyB64: String, payloadB64: String): String? = try {
        aesGcmDecrypt(unb64(groupKeyB64), payloadB64)?.let { String(it, Charsets.UTF_8) }
    } catch (e: Exception) {
        null
    }

    /**
     * Next per-group send counter for group-v2 key derivation, or -1
     * when it could not be persisted (caller falls back to legacy).
     * Persisted before use so a counter is never reused with the
     * same group key + sender.
     */
    @Synchronized
    fun nextGroupCounter(context: Context, groupId: String): Long {
        val state = loadState(context)
        val entryKey = "g|$groupId"
        val entry = state.optJSONObject(entryKey) ?: JSONObject()
        val counter = entry.optLong("next", 0L)
        entry.put("next", counter + 1)
        entry.put("updated", System.currentTimeMillis())
        state.put(entryKey, entry)
        return if (saveState(context, state)) counter else -1L
    }

    private fun groupMessageKey(
        groupKeyB64: String, groupId: String, senderId: String, counter: Long
    ): ByteArray = Ratchet.hkdfSha256(
        unb64(groupKeyB64),
        "mesh-messenger-group-v2|$groupId|$senderId|$counter"
            .toByteArray(Charsets.UTF_8)
    )

    fun encryptGroupV2(
        groupKeyB64: String, groupId: String, senderId: String,
        counter: Long, plaintext: String
    ): String? = try {
        aesGcmEncrypt(
            groupMessageKey(groupKeyB64, groupId, senderId, counter),
            encodePlain(plaintext)
        )
    } catch (e: Exception) {
        null
    }

    fun decryptGroupV2(
        groupKeyB64: String, groupId: String, senderId: String,
        counter: Long, payloadB64: String
    ): String? = try {
        aesGcmDecrypt(
            groupMessageKey(groupKeyB64, groupId, senderId, counter), payloadB64
        )?.let { decodePlain(it) }
    } catch (e: Exception) {
        null
    }

    // -------------------------------------------------------- safety number

    /**
     * Human-comparable fingerprint of both public keys, Signal-style:
     * 12 groups of 5 digits. Same on both phones when keys match.
     */
    fun safetyNumber(context: Context, contactId: String): String? {
        val theirs = Store.contact(context, contactId)?.pubKey ?: return null
        if (theirs.isBlank()) return null
        val mine = myPublicKeyB64(context)
        val joined = listOf(mine, theirs).sorted().joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(joined.toByteArray(Charsets.UTF_8))
        val digits = StringBuilder()
        var i = 0
        while (digits.length < 60) {
            val value = ((digest[i % digest.size].toInt() and 0xFF) shl 8) or
                (digest[(i + 1) % digest.size].toInt() and 0xFF)
            digits.append(String.format("%05d", value % 100000))
            i += 2
        }
        return digits.toString().chunked(5).joinToString(" ")
    }

    // ----------------------------------------------------------------- wipe

    /** Proactive vault migration for crypto preference strings. */
    fun migrateEncryption(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val keys = mutableListOf(
            KEY_SOFTWARE_PRIVATE, KEY_SOFTWARE_PUBLIC,
            KEY_SIGN_PRIVATE, KEY_SIGN_PUBLIC
        )
        for (slot in listOf("eph_cur_epoch", "eph_prev_epoch")) {
            val epoch = prefs.getString(slot, "") ?: ""
            if (epoch.isNotBlank()) keys.add("eph_priv_$epoch")
        }
        LocalVault.migrate(context, PREFS, keys)
    }

    /**
     * Deletes every key this object owns (identity, ephemerals, vault
     * via LocalVault, ratchet state, software keys). Panic wipe only.
     */
    @Synchronized
    fun wipeKeys(context: Context) {
        try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val aliases = ks.aliases().toList()
            for (alias in aliases) {
                if (alias == KEYSTORE_ALIAS || alias.startsWith("mesh_eph_")) {
                    try {
                        ks.deleteEntry(alias)
                    } catch (e: Exception) {
                        // keep wiping the rest
                    }
                }
            }
        } catch (e: Exception) {
            // keep wiping the rest
        }
        LocalVault.deleteKey()
        for (name in listOf(PREFS, RATCHET_PREFS)) {
            try {
                context.getSharedPreferences(name, Context.MODE_PRIVATE)
                    .edit().clear().commit()
                context.deleteSharedPreferences(name)
            } catch (e: Exception) {
                // keep wiping the rest
            }
        }
    }

    // ------------------------------------------------------------ primitives

    /** Flag byte + optionally bucket-padded plaintext (see Ratchet.pad). */
    private fun encodePlain(plaintext: String): ByteArray {
        val data = plaintext.toByteArray(Charsets.UTF_8)
        return if (data.size <= PAD_MAX_PLAIN) {
            byteArrayOf(1) + Ratchet.pad(data)
        } else {
            byteArrayOf(0) + data
        }
    }

    private fun decodePlain(data: ByteArray): String? {
        if (data.isEmpty()) return null
        val rest = data.copyOfRange(1, data.size)
        val plain = when (data[0].toInt()) {
            1 -> Ratchet.unpad(rest) ?: return null
            0 -> rest
            else -> return null
        }
        return String(plain, Charsets.UTF_8)
    }

    private fun aesGcmEncrypt(key: ByteArray, plain: ByteArray): String {
        val iv = ByteArray(12)
        SecureRandom().nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return b64(iv + cipher.doFinal(plain))
    }

    private fun aesGcmDecrypt(key: ByteArray, payloadB64: String): ByteArray? = try {
        val raw = unb64(payloadB64)
        if (raw.size <= 12) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, raw.copyOfRange(0, 12))
            )
            cipher.doFinal(raw.copyOfRange(12, raw.size))
        }
    } catch (e: Exception) {
        null
    }

    fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    fun unb64(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)
}
