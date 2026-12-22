package app.poisq.core

import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Причина, по которой не удалось связаться с сервером, — в объёме, понятном пользователю.
 * Только объясняет уже случившуюся ошибку: на проверку сертификата и ключа не влияет.
 */
enum class ConnectionProblem {
    Offline, HostNotFound, TimedOut, Refused, Interrupted,
    CertificateMismatch, CertificateExpired, CertificateUntrusted, TlsFailed,
    Redirected, AccessDenied, ServerDown, UnexpectedReply;

    companion object {
        /** null — ошибка не сетевая или причина неизвестна. */
        fun of(error: Throwable): ConnectionProblem? = when (error) {
            is UnknownHostException -> HostNotFound
            is SocketTimeoutException -> TimedOut
            is NoRouteToHostException -> Offline
            is ConnectException -> Refused
            // OkHttp сообщает о чужом имени в сертификате так, а не через SSLHandshakeException.
            is SSLPeerUnverifiedException -> CertificateMismatch
            is SSLHandshakeException -> certificateProblem(error)
            is SSLException -> TlsFailed
            is SocketException -> Interrupted
            is InterruptedIOException -> TimedOut             // так OkHttp сообщает об общем тайм-ауте вызова
            else -> null
        }

        /** HTTP-статус, которого Studio не отдаёт: ответил посредник (CDN, обратный прокси). */
        fun ofHttpStatus(status: Int): ConnectionProblem = when (status) {
            in 300..399 -> Redirected
            401, 403 -> AccessDenied
            in 500..Int.MAX_VALUE -> ServerDown
            else -> UnexpectedReply
        }

        /** Точную причину знает цепочка исключений проверки сертификата. */
        private fun certificateProblem(error: SSLHandshakeException): ConnectionProblem {
            var cause: Throwable? = error
            while (cause != null) {
                when (cause) {
                    is CertificateExpiredException, is CertificateNotYetValidException -> return CertificateExpired
                    is CertPathValidatorException -> if (cause.reason == CertPathValidatorException.BasicReason.EXPIRED ||
                        cause.reason == CertPathValidatorException.BasicReason.NOT_YET_VALID
                    ) return CertificateExpired
                }
                cause = cause.cause
            }
            return if (error.cause != null) CertificateUntrusted else TlsFailed
        }
    }
}
