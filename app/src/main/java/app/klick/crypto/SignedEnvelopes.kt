package app.klick.crypto

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/** Canonical tags for the hybrid (Ed25519 + ML-DSA-44) group envelopes. */
object GroupEnvelopeTags {
    const val ADD_V2 = "KLICK_GROUP_ADD_V2"
    const val ROSTER_V2 = "KLICK_GROUP_ROSTER_V2"
    const val LEGACY_ADD_V1 = "BUMPTALK_GROUP_ADD_V1"
    const val LEGACY_ROSTER_V1 = "BUMPTALK_GROUP_ROSTER_V1"
}

/**
 * Canonical hybrid-signed envelopes for:
 *  - `VOUCH`: signed contact introduction card
 *  - `VOUCH_ACCEPT`: explicit mutual acceptance before 1:1 pinning
 *  - `GROUP_MEMBER_ADD`: signed invite adding a pinned friend to a group
 *  - `GROUP_ROSTER_UPDATE`: signed roster snapshot sent to group members
 *
 * New envelopes carry an Ed25519 signature AND an ML-DSA-44 (FIPS 204) signature over the
 * same canonical bytes (which include the signer's ML-DSA-44 public key, so the classical
 * Ed25519 signature also binds the post-quantum key). Both must verify before any local DB
 * state is mutated. Legacy Ed25519-only envelopes are accepted read-only for compatibility
 * with peers pinned before the upgrade, never for peers with a pinned ML-DSA-44 key.
 */
object SignedEnvelopes {
    const val VOUCH_TTL_MS = 7L * 24 * 60 * 60 * 1000L

    data class RosterMember(
        val endpointId: String,
        val callsign: String,
        val syncState: String,
        val isAdmin: Boolean
    )

    data class VouchPayload(
        val vouchId: String,
        val voucherEndpointId: String,
        val voucherCallsign: String,
        val subjectEndpointId: String,
        val subjectEd25519PubB64: String,
        val subjectX25519PubB64: String,
        val subjectCallsign: String,
        val relayHint: String?,
        val issuedAtMs: Long,
        val expiresAtMs: Long,
        val signatureB64: String,
        val voucherMldsa44PubB64: String = "",
        val subjectMldsa44PubB64: String = "",
        val mldsa44SigB64: String = ""
    ) {
        val isHybrid: Boolean
            get() = voucherMldsa44PubB64.isNotBlank() || mldsa44SigB64.isNotBlank()

        fun toJson(): String = JSONObject()
            .put("vouchId", vouchId)
            .put("voucherEndpointId", voucherEndpointId)
            .put("voucherCallsign", voucherCallsign)
            .put("subjectEndpointId", subjectEndpointId)
            .put("subjectEd25519Pub", subjectEd25519PubB64)
            .put("subjectX25519Pub", subjectX25519PubB64)
            .put("subjectCallsign", subjectCallsign)
            .put("relayHint", relayHint ?: "")
            .put("issuedAt", issuedAtMs)
            .put("expiresAt", expiresAtMs)
            .put("signature", signatureB64)
            .put("voucherMldsa44Pub", voucherMldsa44PubB64)
            .put("subjectMldsa44Pub", subjectMldsa44PubB64)
            .put("mldsa44Signature", mldsa44SigB64)
            .toString()

        companion object {
            fun fromJson(json: String): VouchPayload? = try {
                val o = JSONObject(json)
                VouchPayload(
                    vouchId = o.getString("vouchId"),
                    voucherEndpointId = o.getString("voucherEndpointId"),
                    voucherCallsign = o.optString("voucherCallsign", "Friend"),
                    subjectEndpointId = o.getString("subjectEndpointId"),
                    subjectEd25519PubB64 = o.getString("subjectEd25519Pub"),
                    subjectX25519PubB64 = o.getString("subjectX25519Pub"),
                    subjectCallsign = o.getString("subjectCallsign"),
                    relayHint = o.optString("relayHint").takeIf { it.isNotBlank() },
                    issuedAtMs = o.getLong("issuedAt"),
                    expiresAtMs = o.getLong("expiresAt"),
                    signatureB64 = o.getString("signature"),
                    voucherMldsa44PubB64 = o.optString("voucherMldsa44Pub", ""),
                    subjectMldsa44PubB64 = o.optString("subjectMldsa44Pub", ""),
                    mldsa44SigB64 = o.optString("mldsa44Signature", "")
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    data class VouchAcceptPayload(
        val vouchId: String,
        val acceptorEndpointId: String,
        val acceptorCallsign: String,
        val acceptorEd25519PubB64: String,
        val acceptorX25519PubB64: String,
        val voucherEndpointId: String,
        val issuedAtMs: Long,
        val signatureB64: String,
        val acceptorMldsa44PubB64: String = "",
        val mldsa44SigB64: String = ""
    ) {
        val isHybrid: Boolean
            get() = acceptorMldsa44PubB64.isNotBlank() || mldsa44SigB64.isNotBlank()

        fun toJson(): String = JSONObject()
            .put("vouchId", vouchId)
            .put("acceptorEndpointId", acceptorEndpointId)
            .put("acceptorCallsign", acceptorCallsign)
            .put("acceptorEd25519Pub", acceptorEd25519PubB64)
            .put("acceptorX25519Pub", acceptorX25519PubB64)
            .put("voucherEndpointId", voucherEndpointId)
            .put("issuedAt", issuedAtMs)
            .put("signature", signatureB64)
            .put("acceptorMldsa44Pub", acceptorMldsa44PubB64)
            .put("mldsa44Signature", mldsa44SigB64)
            .toString()

        companion object {
            fun fromJson(json: String): VouchAcceptPayload? = try {
                val o = JSONObject(json)
                VouchAcceptPayload(
                    vouchId = o.getString("vouchId"),
                    acceptorEndpointId = o.getString("acceptorEndpointId"),
                    acceptorCallsign = o.optString("acceptorCallsign", "Friend"),
                    acceptorEd25519PubB64 = o.getString("acceptorEd25519Pub"),
                    acceptorX25519PubB64 = o.getString("acceptorX25519Pub"),
                    voucherEndpointId = o.getString("voucherEndpointId"),
                    issuedAtMs = o.getLong("issuedAt"),
                    signatureB64 = o.getString("signature"),
                    acceptorMldsa44PubB64 = o.optString("acceptorMldsa44Pub", ""),
                    mldsa44SigB64 = o.optString("mldsa44Signature", "")
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    data class GroupEnvelopePayload(
        val groupId: String,
        val groupName: String,
        val senderEndpointId: String,
        val senderCallsign: String,
        val targetEndpointId: String?,
        val members: List<RosterMember>,
        val issuedAtMs: Long,
        val signatureB64: String,
        val senderMldsa44PubB64: String = "",
        val mldsa44SigB64: String = ""
    ) {
        val isHybrid: Boolean
            get() = senderMldsa44PubB64.isNotBlank() || mldsa44SigB64.isNotBlank()

        fun toJson(): String {
            val arr = JSONArray()
            for (m in members.sortedBy { it.endpointId }) {
                arr.put(
                    JSONObject()
                        .put("id", m.endpointId)
                        .put("name", m.callsign)
                        .put("state", m.syncState)
                        .put("admin", m.isAdmin)
                )
            }
            return JSONObject()
                .put("groupId", groupId)
                .put("groupName", groupName)
                .put("senderEndpointId", senderEndpointId)
                .put("senderCallsign", senderCallsign)
                .put("targetEndpointId", targetEndpointId ?: "")
                .put("members", arr)
                .put("issuedAt", issuedAtMs)
                .put("signature", signatureB64)
                .put("senderMldsa44Pub", senderMldsa44PubB64)
                .put("mldsa44Signature", mldsa44SigB64)
                .toString()
        }

        companion object {
            fun fromJson(json: String): GroupEnvelopePayload? = try {
                val o = JSONObject(json)
                val arr = o.optJSONArray("members") ?: JSONArray()
                val members = mutableListOf<RosterMember>()
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    members += RosterMember(
                        endpointId = m.getString("id"),
                        callsign = m.optString("name", "Member"),
                        syncState = m.optString("state", "SYNCED"),
                        isAdmin = m.optBoolean("admin", false)
                    )
                }
                GroupEnvelopePayload(
                    groupId = o.getString("groupId"),
                    groupName = o.getString("groupName"),
                    senderEndpointId = o.getString("senderEndpointId"),
                    senderCallsign = o.optString("senderCallsign", "Friend"),
                    targetEndpointId = o.optString("targetEndpointId").takeIf { it.isNotBlank() },
                    members = members,
                    issuedAtMs = o.getLong("issuedAt"),
                    signatureB64 = o.getString("signature"),
                    senderMldsa44PubB64 = o.optString("senderMldsa44Pub", ""),
                    mldsa44SigB64 = o.optString("mldsa44Signature", "")
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    // ---- Signing ----

    fun signVouch(
        keystore: KeystoreManager,
        vouchId: String,
        voucherCallsign: String,
        subjectEndpointId: String,
        subjectEd25519PubB64: String,
        subjectX25519PubB64: String,
        subjectCallsign: String,
        relayHint: String?,
        subjectMldsa44PubB64: String = "",
        issuedAtMs: Long = System.currentTimeMillis(),
        expiresAtMs: Long = issuedAtMs + VOUCH_TTL_MS
    ): VouchPayload {
        val identity = keystore.localIdentity()
        val voucherId = identity.ed25519FingerprintHex
        val voucherPqPubB64 = Base64.encodeToString(identity.mldsa44PublicKey, Base64.NO_WRAP)
        val canonical = canonicalVouchV2Bytes(
            vouchId, voucherId, subjectEndpointId, subjectEd25519PubB64,
            subjectX25519PubB64, subjectMldsa44PubB64, subjectCallsign, relayHint ?: "",
            issuedAtMs, expiresAtMs, voucherPqPubB64
        )
        val sig = keystore.hybridSign(canonical)
        return VouchPayload(
            vouchId = vouchId,
            voucherEndpointId = voucherId,
            voucherCallsign = voucherCallsign,
            subjectEndpointId = subjectEndpointId,
            subjectEd25519PubB64 = subjectEd25519PubB64,
            subjectX25519PubB64 = subjectX25519PubB64,
            subjectCallsign = subjectCallsign,
            relayHint = relayHint,
            issuedAtMs = issuedAtMs,
            expiresAtMs = expiresAtMs,
            signatureB64 = Base64.encodeToString(sig.ed25519Sig, Base64.NO_WRAP),
            voucherMldsa44PubB64 = voucherPqPubB64,
            subjectMldsa44PubB64 = subjectMldsa44PubB64,
            mldsa44SigB64 = Base64.encodeToString(sig.mldsa44Sig, Base64.NO_WRAP)
        )
    }

    fun verifyVouch(
        payload: VouchPayload,
        voucherEd25519Pub: ByteArray,
        expectedVoucherMldsa44Pub: ByteArray? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (payload.expiresAtMs <= nowMs) return false
        val sig = try { Base64.decode(payload.signatureB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
        if (sig.size != Ed25519.SIGNATURE_SIZE) return false
        if (payload.isHybrid) {
            val pqPub = try { Base64.decode(payload.voucherMldsa44PubB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
            val pqSig = try { Base64.decode(payload.mldsa44SigB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
            if (!MlDsa44.isValidPublicKey(pqPub) || !MlDsa44.isValidSignature(pqSig)) return false
            val canonical = canonicalVouchV2Bytes(
                payload.vouchId, payload.voucherEndpointId, payload.subjectEndpointId,
                payload.subjectEd25519PubB64, payload.subjectX25519PubB64, payload.subjectMldsa44PubB64,
                payload.subjectCallsign, payload.relayHint ?: "", payload.issuedAtMs, payload.expiresAtMs,
                payload.voucherMldsa44PubB64
            )
            return HybridSignatureVerifier.verify(
                voucherEd25519Pub, pqPub, canonical, sig, pqSig, expectedVoucherMldsa44Pub
            )
        }
        // Legacy Ed25519-only vouch: reject if the voucher is already pinned with a PQ key.
        if (expectedVoucherMldsa44Pub != null) return false
        val canonical = canonicalVouchV1Bytes(
            payload.vouchId, payload.voucherEndpointId, payload.subjectEndpointId,
            payload.subjectEd25519PubB64, payload.subjectX25519PubB64, payload.subjectCallsign,
            payload.relayHint ?: "", payload.issuedAtMs, payload.expiresAtMs
        )
        return Ed25519.verify(voucherEd25519Pub, canonical, sig)
    }

    fun signVouchAccept(
        keystore: KeystoreManager,
        vouchId: String,
        acceptorCallsign: String,
        voucherEndpointId: String,
        issuedAtMs: Long = System.currentTimeMillis()
    ): VouchAcceptPayload {
        val id = keystore.localIdentity()
        val edB64 = Base64.encodeToString(id.ed25519PublicKey, Base64.NO_WRAP)
        val xB64 = Base64.encodeToString(id.x25519PublicKey, Base64.NO_WRAP)
        val pqPubB64 = Base64.encodeToString(id.mldsa44PublicKey, Base64.NO_WRAP)
        val canonical = canonicalVouchAcceptV2Bytes(
            vouchId, id.ed25519FingerprintHex, voucherEndpointId, edB64, xB64, issuedAtMs, pqPubB64
        )
        val sig = keystore.hybridSign(canonical)
        return VouchAcceptPayload(
            vouchId = vouchId,
            acceptorEndpointId = id.ed25519FingerprintHex,
            acceptorCallsign = acceptorCallsign,
            acceptorEd25519PubB64 = edB64,
            acceptorX25519PubB64 = xB64,
            voucherEndpointId = voucherEndpointId,
            issuedAtMs = issuedAtMs,
            signatureB64 = Base64.encodeToString(sig.ed25519Sig, Base64.NO_WRAP),
            acceptorMldsa44PubB64 = pqPubB64,
            mldsa44SigB64 = Base64.encodeToString(sig.mldsa44Sig, Base64.NO_WRAP)
        )
    }

    fun verifyVouchAccept(payload: VouchAcceptPayload): Boolean {
        val pub = try { Base64.decode(payload.acceptorEd25519PubB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
        val sig = try { Base64.decode(payload.signatureB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
        if (pub.size != 32 || sig.size != Ed25519.SIGNATURE_SIZE) return false
        val expectedId = CryptoPrimitives.toHexLower(CryptoPrimitives.sha256(pub))
        if (expectedId != payload.acceptorEndpointId) return false
        if (payload.isHybrid) {
            val pqPub = try { Base64.decode(payload.acceptorMldsa44PubB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
            val pqSig = try { Base64.decode(payload.mldsa44SigB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
            if (!MlDsa44.isValidPublicKey(pqPub) || !MlDsa44.isValidSignature(pqSig)) return false
            val canonical = canonicalVouchAcceptV2Bytes(
                payload.vouchId, payload.acceptorEndpointId, payload.voucherEndpointId,
                payload.acceptorEd25519PubB64, payload.acceptorX25519PubB64, payload.issuedAtMs,
                payload.acceptorMldsa44PubB64
            )
            return HybridSignatureVerifier.verify(pub, pqPub, canonical, sig, pqSig)
        }
        val canonical = canonicalVouchAcceptV1Bytes(
            payload.vouchId, payload.acceptorEndpointId, payload.voucherEndpointId,
            payload.acceptorEd25519PubB64, payload.acceptorX25519PubB64, payload.issuedAtMs
        )
        return Ed25519.verify(pub, canonical, sig)
    }

    fun signGroupEnvelope(
        keystore: KeystoreManager,
        tag: String,
        groupId: String,
        groupName: String,
        senderCallsign: String,
        targetEndpointId: String?,
        members: List<RosterMember>,
        issuedAtMs: Long = System.currentTimeMillis()
    ): GroupEnvelopePayload {
        val identity = keystore.localIdentity()
        val senderId = identity.ed25519FingerprintHex
        val pqPubB64 = Base64.encodeToString(identity.mldsa44PublicKey, Base64.NO_WRAP)
        val canonical = canonicalGroupHybridBytes(
            tag, groupId, groupName, senderId, targetEndpointId ?: "", members, issuedAtMs, pqPubB64
        )
        val sig = keystore.hybridSign(canonical)
        return GroupEnvelopePayload(
            groupId = groupId,
            groupName = groupName,
            senderEndpointId = senderId,
            senderCallsign = senderCallsign,
            targetEndpointId = targetEndpointId,
            members = members,
            issuedAtMs = issuedAtMs,
            signatureB64 = Base64.encodeToString(sig.ed25519Sig, Base64.NO_WRAP),
            senderMldsa44PubB64 = pqPubB64,
            mldsa44SigB64 = Base64.encodeToString(sig.mldsa44Sig, Base64.NO_WRAP)
        )
    }

    fun verifyGroupEnvelope(
        tag: String,
        payload: GroupEnvelopePayload,
        senderEd25519Pub: ByteArray,
        expectedSenderMldsa44Pub: ByteArray? = null
    ): Boolean {
        val sig = try { Base64.decode(payload.signatureB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
        if (sig.size != Ed25519.SIGNATURE_SIZE) return false
        if (payload.isHybrid) {
            val pqPub = try { Base64.decode(payload.senderMldsa44PubB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
            val pqSig = try { Base64.decode(payload.mldsa44SigB64, Base64.NO_WRAP) } catch (_: Exception) { return false }
            if (!MlDsa44.isValidPublicKey(pqPub) || !MlDsa44.isValidSignature(pqSig)) return false
            val canonical = canonicalGroupHybridBytes(
                tag, payload.groupId, payload.groupName, payload.senderEndpointId,
                payload.targetEndpointId ?: "", payload.members, payload.issuedAtMs,
                payload.senderMldsa44PubB64
            )
            return HybridSignatureVerifier.verify(
                senderEd25519Pub, pqPub, canonical, sig, pqSig, expectedSenderMldsa44Pub
            )
        }
        // Legacy Ed25519-only group envelope: reject if the sender is pinned with a PQ key.
        if (expectedSenderMldsa44Pub != null) return false
        val canonical = canonicalGroupV1Bytes(
            tag, payload.groupId, payload.groupName, payload.senderEndpointId,
            payload.targetEndpointId ?: "", payload.members, payload.issuedAtMs
        )
        return Ed25519.verify(senderEd25519Pub, canonical, sig)
    }

    private fun canonicalVouchV1Bytes(
        vouchId: String,
        voucherId: String,
        subjectId: String,
        subjectEdB64: String,
        subjectXB64: String,
        subjectCallsign: String,
        relayHint: String,
        issuedAt: Long,
        expiresAt: Long
    ): ByteArray = "BUMPTALK_VOUCH_V1|$vouchId|$voucherId|$subjectId|$subjectEdB64|$subjectXB64|$subjectCallsign|$relayHint|$issuedAt|$expiresAt"
        .toByteArray(StandardCharsets.UTF_8)

    private fun canonicalVouchV2Bytes(
        vouchId: String,
        voucherId: String,
        subjectId: String,
        subjectEdB64: String,
        subjectXB64: String,
        subjectPqPubB64: String,
        subjectCallsign: String,
        relayHint: String,
        issuedAt: Long,
        expiresAt: Long,
        voucherPqPubB64: String
    ): ByteArray = "KLICK_VOUCH_V2|$vouchId|$voucherId|$subjectId|$subjectEdB64|$subjectXB64|$subjectPqPubB64|$subjectCallsign|$relayHint|$issuedAt|$expiresAt|$voucherPqPubB64"
        .toByteArray(StandardCharsets.UTF_8)

    private fun canonicalVouchAcceptV1Bytes(
        vouchId: String,
        acceptorId: String,
        voucherId: String,
        edB64: String,
        xB64: String,
        issuedAt: Long
    ): ByteArray = "BUMPTALK_VOUCH_ACCEPT_V1|$vouchId|$acceptorId|$voucherId|$edB64|$xB64|$issuedAt"
        .toByteArray(StandardCharsets.UTF_8)

    private fun canonicalVouchAcceptV2Bytes(
        vouchId: String,
        acceptorId: String,
        voucherId: String,
        edB64: String,
        xB64: String,
        issuedAt: Long,
        acceptorPqPubB64: String
    ): ByteArray = "KLICK_VOUCH_ACCEPT_V2|$vouchId|$acceptorId|$voucherId|$edB64|$xB64|$issuedAt|$acceptorPqPubB64"
        .toByteArray(StandardCharsets.UTF_8)

    private fun canonicalGroupV1Bytes(
        tag: String,
        groupId: String,
        groupName: String,
        senderId: String,
        targetId: String,
        members: List<RosterMember>,
        issuedAt: Long
    ): ByteArray {
        val memberStr = members.sortedBy { it.endpointId }
            .joinToString(",") { "${it.endpointId}:${it.callsign}:${it.isAdmin}" }
        return "$tag|$groupId|$groupName|$senderId|$targetId|$memberStr|$issuedAt"
            .toByteArray(StandardCharsets.UTF_8)
    }

    private fun canonicalGroupHybridBytes(
        tag: String,
        groupId: String,
        groupName: String,
        senderId: String,
        targetId: String,
        members: List<RosterMember>,
        issuedAt: Long,
        senderPqPubB64: String
    ): ByteArray {
        val memberStr = members.sortedBy { it.endpointId }
            .joinToString(",") { "${it.endpointId}:${it.callsign}:${it.isAdmin}" }
        return "$tag|$groupId|$groupName|$senderId|$targetId|$memberStr|$issuedAt|$senderPqPubB64"
            .toByteArray(StandardCharsets.UTF_8)
    }
}
