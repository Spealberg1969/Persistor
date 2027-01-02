package com.persistor

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.OutputStream
import java.security.KeyStore
import java.util.Properties
import javax.activation.DataHandler
import javax.activation.DataSource
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart

/** Логин Gmail и пароль приложения. Пароль зашифрован ключом из Android Keystore. */
object SmtpAccount {
    private const val ALIAS = "persistor_smtp"

    fun prefs(c: Context) = c.applicationContext.getSharedPreferences("smtp", Context.MODE_PRIVATE)

    fun email(c: Context): String = prefs(c).getString("email", "").orEmpty()

    fun password(c: Context): String? = runCatching {
        val data = Base64.decode(prefs(c).getString("pass", null)!!, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    }.getOrNull()

    fun save(c: Context, email: String, password: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.iv + cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        prefs(c).edit()
            .putString("email", email)
            .putString("pass", Base64.encodeToString(data, Base64.NO_WRAP))
            .putBoolean("auth_failed", false)
            .apply()
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }
}

/** Отправка через smtp.gmail.com (механизм из ZipMailer). Вызывать не из главного потока. */
object SmtpSender {
    const val MAX_BYTES = 18_000_000L // лимит Gmail 25 МБ с учётом base64

    private fun session(user: String, pass: String): Session {
        val props = Properties().apply {
            put("mail.smtp.auth", "true")
            put("mail.smtp.starttls.enable", "true")
            put("mail.smtp.starttls.required", "true")
            put("mail.smtp.ssl.checkserveridentity", "true")
            put("mail.smtp.host", "smtp.gmail.com")
            put("mail.smtp.port", "587")
            put("mail.smtp.connectiontimeout", "20000")
            put("mail.smtp.timeout", "30000")
            put("mail.smtp.writetimeout", "60000")
        }
        return Session.getInstance(props, object : Authenticator() {
            override fun getPasswordAuthentication() = PasswordAuthentication(user, pass)
        })
    }

    fun checkLogin(user: String, pass: String) {
        val transport = session(user, pass).getTransport("smtp")
        try {
            transport.connect("smtp.gmail.com", 587, user, pass)
        } finally {
            transport.close()
        }
    }

    fun send(c: Context, user: String, pass: String, to: List<String>, subject: String, zip: Uri, name: String) {
        val source = object : DataSource {
            override fun getInputStream() = c.contentResolver.openInputStream(zip)!!
            override fun getOutputStream(): OutputStream = throw UnsupportedOperationException()
            override fun getContentType() = "application/zip"
            override fun getName() = name
        }
        val message = MimeMessage(session(user, pass)).apply {
            setFrom(InternetAddress(user))
            setRecipients(Message.RecipientType.TO, InternetAddress.parse(to.joinToString(",")))
            setSubject(subject, "UTF-8")
            setContent(
                MimeMultipart().apply {
                    addBodyPart(MimeBodyPart().apply { setText(name, "UTF-8") })
                    addBodyPart(
                        MimeBodyPart().apply {
                            dataHandler = DataHandler(source)
                            fileName = name
                        },
                    )
                },
            )
        }
        Transport.send(message)
    }
}
