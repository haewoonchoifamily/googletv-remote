package io.github.haewoonchoi.gtvremote.tv

open class TvException(message: String, cause: Throwable? = null) : Exception(message, cause)
class CannotConnectException(message: String, cause: Throwable? = null) : TvException(message, cause)
/** definite=true: TV가 인증서를 명확히 거부(TLS alert). false: 메시지 없이 끊김(일시적 문제일 수도 있음). */
class NeedsPairingException(cause: Throwable? = null, val definite: Boolean = true) : TvException("페어링이 필요합니다", cause)
class InvalidCodeException(message: String) : TvException(message)
