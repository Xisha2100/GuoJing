package com.xisha.guojing.data

import android.content.ContentResolver
import androidx.core.net.toUri
import com.xisha.guojing.session.PairingDocuments
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class LocalPairingDocuments(private val resolver: ContentResolver) : PairingDocuments {
    private fun contentUri(value: String) = value.toUri().also {
        require(it.scheme == ContentResolver.SCHEME_CONTENT)
    }

    override suspend fun writeRequest(destination: String, csr: String) = withContext(Dispatchers.IO) {
        requireNotNull(resolver.openOutputStream(contentUri(destination), "wt")).use {
            it.write(csr.toByteArray(Charsets.US_ASCII))
        }
    }

    override suspend fun readCertificate(source: String): String = withContext(Dispatchers.IO) {
        requireNotNull(resolver.openInputStream(contentUri(source))).use { input ->
            val output = ByteArrayOutputStream()
            val chunk = ByteArray(1024)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                require(count > 0 && output.size() + count <= MAX_PEM_BYTES)
                output.write(chunk, 0, count)
            }
            output.toString("US-ASCII")
        }
    }
}
