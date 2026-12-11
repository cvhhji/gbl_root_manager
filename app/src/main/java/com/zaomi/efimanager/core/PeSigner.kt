package com.zaomi.efimanager.core

import java.io.ByteArrayOutputStream
import java.math.BigInteger











object PeSigner {
    private const val PE_DIR_SECURITY = 4



    private fun der(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        var len = content.size
        if (len < 0x80) {
            out.write(len)
        } else {
            var n = 0
            var v = len
            while (v > 0) { n++; v = v shr 8 }
            out.write(0x80 or n)
            for (shift in (n - 1) * 8 downTo 0 step 8) {
                out.write((len shr shift) and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun seq(vararg parts: ByteArray) = der(0x30, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun set(vararg parts: ByteArray) = der(0x31, parts.fold(ByteArray(0)) { a, b -> a + b })
    private fun octet(b: ByteArray) = der(0x04, b)
    private fun int(v: BigInteger) = der(0x02, v.toByteArray())
    private fun int(v: Long) = int(BigInteger.valueOf(v))
    private fun nullParams() = byteArrayOf(0x05, 0x00)
    private fun ctx(n: Int, content: ByteArray) = der(0xA0 or n, content)

    private fun oid(oid: String): ByteArray {
        val parts = oid.split(".").map { it.toInt() }
        val body = ByteArrayOutputStream()
        body.write(parts[0] * 40 + parts[1])
        for (i in 2 until parts.size) {
            var v = parts[i]
            val stack = mutableListOf<Int>()
            stack.add(0, v and 0x7F)
            v = v shr 7
            while (v > 0) {
                stack.add(0, (v and 0x7F) or 0x80)
                v = v shr 7
            }
            for (b in stack) body.write(b)
        }
        return der(0x06, body.toByteArray())
    }



    private class DerReader(private val buf: ByteArray, private var pos: Int = 0) {
        fun read(): Pair<Int, ByteArray> {
            val tag = buf[pos].toInt() and 0xFF
            var p = pos + 1
            var len = buf[p].toInt() and 0xFF
            p++
            if (len and 0x80 != 0) {
                val n = len and 0x7F
                len = 0
                repeat(n) { len = (len shl 8) or (buf[p].toInt() and 0xFF); p++ }
            }
            val content = buf.copyOfRange(p, p + len)
            pos = p + len
            return tag to content
        }

        fun atEnd(): Boolean = pos >= buf.size
    }


    fun certIssuerAndSerial(certDer: ByteArray): Pair<ByteArray, BigInteger> {
        val top = DerReader(certDer)
        val (t1, cert) = top.read()
        require(t1 == 0x30)
        val r = DerReader(cert)
        val (tt, tbs) = r.read()
        require(tt == 0x30)
        val t = DerReader(tbs)
        var (tag, v) = t.read()
        if (tag == 0xA0) {
            val p = t.read(); tag = p.first; v = p.second
        }
        require(tag == 0x02)
        val serial = BigInteger(1, v)
        t.read()


        val (iTag, iContent) = t.read()
        require(iTag == 0x30)
        return der(iTag, iContent) to serial
    }



    private val OID_SIGNED_DATA = "1.2.840.113549.1.7.2"
    private val OID_DATA = "1.2.840.113549.1.7.1"
    private val OID_SHA256 = "2.16.840.1.101.3.4.2.1"
    private val OID_RSA = "1.2.840.113549.1.1.1"







    fun buildPkcs7(certDer: ByteArray, signature: ByteArray): ByteArray {
        val (issuer, serial) = certIssuerAndSerial(certDer)
        val signerInfo = seq(
            int(1),
            seq(issuer, int(serial)),
            seq(oid(OID_SHA256)),
            seq(oid(OID_RSA), nullParams()),
            octet(signature),
        )
        val signedData = seq(
            int(1),
            set(seq(oid(OID_SHA256))),
            seq(oid(OID_DATA)),
            ctx(0, certDer),
            set(signerInfo),
        )
        return seq(oid(OID_SIGNED_DATA), ctx(0, signedData))
    }



    class PeLayout(val checksumOff: Int, val secDirOff: Int, val sizeOfHeaders: Int)

    fun peLayout(blob: ByteArray): PeLayout {
        require(blob.size > 0x40) { "not a PE image" }
        val peOff = u32(blob, 0x3c)
        require(peOff >= 0 && peOff + 4 <= blob.size &&
                blob[peOff] == 'P'.code.toByte() &&
                blob[peOff + 1] == 'E'.code.toByte()) { "not a PE image" }
        val optOff = peOff + 4 + 20
        require(optOff + 64 <= blob.size) { "truncated optional header" }
        val magic = u16(blob, optOff)
        val dataDirOff = when (magic) {
            0x010b -> optOff + 96
            0x020b -> optOff + 112
            else -> throw IllegalArgumentException("bad optional header magic")
        }
        val checksumOff = optOff + 64
        val secDirOff = dataDirOff + PE_DIR_SECURITY * 8
        require(secDirOff + 8 <= blob.size) { "truncated security directory" }
        val sizeOfHeaders = u32(blob, optOff + 60)
        require(sizeOfHeaders in 1..blob.size &&
                checksumOff + 4 <= secDirOff &&
                secDirOff + 8 <= sizeOfHeaders) { "bad PE headers" }
        return PeLayout(checksumOff, secDirOff, sizeOfHeaders)
    }

    private fun u16(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8))

    private fun u32(b: ByteArray, o: Int): Int =
        (u16(b, o) or (u16(b, o + 2) shl 16))

    private fun put32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v shr 8) and 0xFF).toByte()
        b[o + 2] = ((v shr 16) and 0xFF).toByte()
        b[o + 3] = ((v shr 24) and 0xFF).toByte()
    }


    fun hasSignature(blob: ByteArray): Boolean {
        val l = peLayout(blob)
        val size = u32(blob, l.secDirOff + 4)
        return size != 0
    }


    fun stripSignature(blob: ByteArray): ByteArray {
        val l = peLayout(blob)
        val off = u32(blob, l.secDirOff)
        val size = u32(blob, l.secDirOff + 4)
        if (size == 0 || off == 0) return blob
        require(size > 0 && off >= l.sizeOfHeaders &&
                off.toLong() + size <= blob.size) {
            "bad certificate table"
        }
        val out = ByteArray(blob.size - size)
        System.arraycopy(blob, 0, out, 0, off)
        System.arraycopy(blob, off + size, out, off, blob.size - off - size)
        put32(out, l.secDirOff, 0)
        put32(out, l.secDirOff + 4, 0)
        return out
    }


    private fun certificateTable(blob: ByteArray): ByteArray? {
        val l = peLayout(blob)
        val off = u32(blob, l.secDirOff)
        val size = u32(blob, l.secDirOff + 4)
        if (size <= 8 || off <= 0 || off + size > blob.size) return null
        val wLength = u16(blob, off)
        if (wLength <= 8 || off + wLength > blob.size) return null
        return blob.copyOfRange(off + 8, off + wLength)
    }


    private fun signedData(pkcs7: ByteArray): DerReader? {
        val top = DerReader(pkcs7)
        val (t0, contentInfo) = top.read()
        if (t0 != 0x30) return null
        val ci = DerReader(contentInfo)
        ci.read()
        val (t1, explicit) = ci.read()
        if (t1 != 0xA0) return null
        val (t2, body) = DerReader(explicit).read()
        if (t2 != 0x30) return null
        return DerReader(body)
    }


    fun signerCert(blob: ByteArray): ByteArray? {
        val pkcs7 = certificateTable(blob) ?: return null
        return try {
            val sd = signedData(pkcs7) ?: return null
            sd.read()
            sd.read()
            sd.read()
            val (t, certs) = sd.read()
            if (t != 0xA0) return null
            val (ct, cert) = DerReader(certs).read()
            if (ct != 0x30) return null
            der(ct, cert)
        } catch (e: Exception) {
            null
        }
    }


    fun signerSignature(blob: ByteArray): ByteArray? {
        val pkcs7 = certificateTable(blob) ?: return null
        return try {
            val sd = signedData(pkcs7) ?: return null
            sd.read()
            sd.read()
            sd.read()
            var next = sd.read()
            if (next.first == 0xA0) next = sd.read()
            if (next.first != 0x31) return null
            val (st, signerInfo) = DerReader(next.second).read()
            if (st != 0x30) return null
            val si = DerReader(signerInfo)
            var signature: ByteArray? = null
            while (!si.atEnd()) {
                val e = si.read()
                if (e.first == 0x04) signature = e.second
            }
            signature
        } catch (e: Exception) {
            null
        }
    }







    fun isTrustedSignature(blob: ByteArray, trustedCert: ByteArray?): Boolean {
        if (trustedCert == null) return false
        val certDer = signerCert(blob) ?: return false
        if (!certDer.contentEquals(trustedCert)) return false
        val sig = signerSignature(blob) ?: return false
        return try {
            val cert = java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(certDer.inputStream())
            val verifier = java.security.Signature.getInstance("SHA256withRSA")
            verifier.initVerify(cert)
            verifier.update(canonicalStream(blob))
            verifier.verify(sig)
        } catch (e: Exception) {
            false
        }
    }






    fun canonicalStream(blob: ByteArray): ByteArray {
        val l = peLayout(blob)
        val sdOff = u32(blob, l.secDirOff)
        val sdSize = u32(blob, l.secDirOff + 4)
        val certStart: Int
        val certEnd: Int
        if (sdSize > 0) {
            require(sdOff >= l.sizeOfHeaders &&
                    sdOff.toLong() + sdSize <= blob.size) {
                "bad certificate table"
            }
            certStart = sdOff
            certEnd = sdOff + sdSize
        } else if (sdSize == 0) {
            certStart = blob.size
            certEnd = blob.size
        } else {
            throw IllegalArgumentException("bad certificate table size")
        }
        val out = ByteArrayOutputStream()
        out.write(blob, 0, l.checksumOff)
        out.write(blob, l.checksumOff + 4, l.secDirOff - l.checksumOff - 4)
        out.write(ByteArray(8))
        out.write(blob, l.secDirOff + 8, l.sizeOfHeaders - l.secDirOff - 8)
        out.write(blob, l.sizeOfHeaders, certStart - l.sizeOfHeaders)
        out.write(blob, certEnd, blob.size - certEnd)
        return out.toByteArray()
    }






    fun assembleSigned(blob: ByteArray, certDer: ByteArray,
                       signature: ByteArray): ByteArray {
        require(!hasSignature(blob)) { "strip before assembling" }
        val pkcs7 = buildPkcs7(certDer, signature)
        val l = peLayout(blob)



        var entry = ByteArray(8) + pkcs7
        if (entry.size % 8 != 0) {
            entry += ByteArray(8 - entry.size % 8)
        }
        entry[0] = (8 + pkcs7.size and 0xFF).toByte()
        entry[1] = ((8 + pkcs7.size) shr 8 and 0xFF).toByte()
        entry[2] = 0x00; entry[3] = 0x02
        entry[4] = 0x02; entry[5] = 0x00
        entry[6] = 0x00; entry[7] = 0x00

        val out = blob + entry
        put32(out, l.secDirOff, blob.size)
        put32(out, l.secDirOff + 4, entry.size)
        return out
    }






    fun digestInfo(hash: ByteArray): ByteArray =
        seq(seq(oid(OID_SHA256), nullParams()), octet(hash))


    fun canonicalHash(canonical: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(canonical)


    fun prepare(blob: ByteArray): Pair<ByteArray, ByteArray> =

        stripSignature(blob).let { it to canonicalStream(it) }
}
