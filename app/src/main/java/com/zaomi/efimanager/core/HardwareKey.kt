package com.zaomi.efimanager.core

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.Certificate
import java.security.spec.RSAKeyGenParameterSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.security.auth.x500.X500Principal










object HardwareKey {





    const val ALIAS = "sfb_boot_cert_v2"
    private const val PROVIDER = "AndroidKeyStore"
    private const val SIG_ALGORITHM = "NONEwithRSA"










    private val crypto = Executors.newSingleThreadExecutor { r ->
        Thread(r, "keystore-sign").apply { isDaemon = true }
    }

    fun hasSecureLockScreen(activity: Activity): Boolean {
        return hasSecureLockScreen(activity as android.content.Context)
    }





    fun hasSecureLockScreen(context: android.content.Context): Boolean {
        val km = context.getSystemService(android.app.KeyguardManager::class.java)
        return km != null && km.isDeviceSecure
    }

    fun exists(): Boolean = try {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        ks.getCertificate(ALIAS) != null
    } catch (e: Exception) {
        false
    }


    fun delete() {
        try {
            val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
            if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
        } catch (e: Exception) {

        }
    }


    fun generate() {
        if (exists()) return
        try {
            generate(strongBox = true)
        } catch (e: StrongBoxUnavailableException) {
            generate(strongBox = false)
        }
    }

    private fun generate(strongBox: Boolean) {
        val b = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(
                RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
            .setDigests(KeyProperties.DIGEST_NONE)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
            .setCertificateSubject(X500Principal("CN=sfb boot cert"))
            .setCertificateSerialNumber(
                java.math.BigInteger.valueOf(System.currentTimeMillis()))
            .setCertificateNotBefore(java.util.Date())
            .setCertificateNotAfter(java.util.Date(
                System.currentTimeMillis() + 10000L * 24 * 3600 * 1000))
            .setUserAuthenticationRequired(true)


            .setUserAuthenticationParameters(
                0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        if (strongBox) {
            b.setIsStrongBoxBacked(true)
        }
        val kpg = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_RSA, PROVIDER)
        kpg.initialize(b.build())
        kpg.generateKeyPair()
    }


    fun certDer(): ByteArray? = try {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        ks.getCertificate(ALIAS)?.encoded
    } catch (e: Exception) {
        null
    }

    @Suppress("unused")
    fun signBlocking(activity: Activity, data: ByteArray,
                     err: AtomicReference<String>): ByteArray? {
        val latch = CountDownLatch(1)
        val out = AtomicReference<ByteArray?>(null)
        activity.runOnUiThread {
            sign(activity, data, object : SignCallback {
                override fun onSigned(signature: ByteArray) {
                    out.set(signature); latch.countDown()
                }
                override fun onFailed(message: String) {
                    err.set(message); latch.countDown()
                }
            })
        }
        latch.await()
        return out.get()
    }

    interface SignCallback {
        fun onSigned(signature: ByteArray)
        fun onFailed(message: String)
    }






    fun sign(activity: Activity, digestInfo: ByteArray, cb: SignCallback) {
        try {
            val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
            val key = ks.getKey(ALIAS, null) as? PrivateKey
            if (key == null) {
                cb.onFailed("no key"); return
            }

            val signature = Signature.getInstance(SIG_ALGORITHM)
            signature.initSign(key)

            val prompt = BiometricPrompt.Builder(activity)
                .setTitle(activity.getString(
                    com.zaomi.efimanager.R.string.sb_prompt_title))
                .setSubtitle(activity.getString(
                    com.zaomi.efimanager.R.string.sb_prompt_subtitle))
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .build()

            prompt.authenticate(
                BiometricPrompt.CryptoObject(signature),
                CancellationSignal(),
                activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(
                        result: BiometricPrompt.AuthenticationResult) {




                        crypto.execute {
                            try {
                                signature.update(digestInfo)
                                cb.onSigned(signature.sign())
                            } catch (e: Exception) {
                                cb.onFailed(e.message ?: e.toString())
                            }
                        }
                    }

                    override fun onAuthenticationError(code: Int, msg: CharSequence) {
                        cb.onFailed(msg.toString())
                    }

                    override fun onAuthenticationFailed() {

                    }
                })
        } catch (e: Exception) {
            cb.onFailed(e.message ?: e.toString())
        }
    }
}
