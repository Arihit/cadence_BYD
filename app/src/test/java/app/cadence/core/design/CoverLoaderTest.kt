package app.cadence.core.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class CoverLoaderTest {

    @Test
    fun transientHttpStatusesAreRetriedAndClientErrorsAreNot() {
        assertTrue(isTransientHttpStatus(429))
        assertTrue(isTransientHttpStatus(500))
        assertTrue(isTransientHttpStatus(502))
        assertTrue(isTransientHttpStatus(503))
        assertTrue(isTransientHttpStatus(504))

        assertFalse(isTransientHttpStatus(400))
        assertFalse(isTransientHttpStatus(403))
        assertFalse(isTransientHttpStatus(404))
        assertFalse(isTransientHttpStatus(200))
    }

    @Test
    fun transientNetworkExceptionsAreDetectedIncludingWrappedCauses() {
        assertTrue(isTransientNetworkError(UnknownHostException("is1-ssl.mzstatic.com")))
        assertTrue(isTransientNetworkError(SocketTimeoutException("timeout")))
        assertTrue(isTransientNetworkError(InterruptedIOException("timeout")))
        assertTrue(isTransientNetworkError(ConnectException("refused")))
        assertTrue(isTransientNetworkError(SSLHandshakeException("reset")))
        assertTrue(isTransientNetworkError(IOException("wrapped", UnknownHostException("dns"))))

        assertFalse(isTransientNetworkError(IOException("disk full")))
        assertFalse(isTransientNetworkError(IllegalStateException("bad state")))
    }

    @Test
    fun coverIdIgnoresEphemeralBlobstoreSignatures() {
        val u1 = "https://store-033.blobstore.apple.com/sq-mq-us-033-000002/4b/94/44/uuid/image?a=ONE&e=100"
        val u2 = "https://store-033.blobstore.apple.com/sq-mq-us-033-000002/4b/94/44/uuid/image?a=TWO&e=200"
        assertEquals(coverId(u1), coverId(u2))
    }
}
