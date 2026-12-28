package dev.telegrammcp.server.auth

import java.time.Instant

// ── Request DTOs ────────────────────────────────────────────────────────────

data class CredentialsRequest(
    val apiId: Int,
    val apiHash: String,
    val phoneNumber: String? = null,
)

data class SubmitCodeRequest(
    val code: String,
)

data class SubmitPasswordRequest(
    val password: String,
)

// ── Response DTO ────────────────────────────────────────────────────────────

data class AuthStateDto(
    val state: String,
    val phoneNumber: String? = null,
    /** Where Telegram delivered the login code — see [AuthCodeChannel]. */
    val codeChannel: String? = null,
    /** Channel a resend would use, when TDLib offers one. */
    val nextCodeChannel: String? = null,
    /** Seconds until a resend is allowed, when TDLib reports it. */
    val resendTimeoutSeconds: Int? = null,
    val qrLink: String? = null,
    val passwordHint: String? = null,
    val errorMessage: String? = null,
    val timestamp: Instant,
    /**
     * Outcome for logout states and `/auth/logout` responses (`completed` when
     * TDLib finished `LogOut` and reached `AuthorizationStateClosed`, `pending`,
     * `failed`, `timedOut`, `cancelledLocally`).
     */
    val logoutOutcome: String? = null,
) {
    companion object {
        fun from(authState: AuthState): AuthStateDto = when (authState) {
            is AuthState.Idle -> AuthStateDto(
                state = authState.name,
                timestamp = authState.timestamp,
            )
            is AuthState.WaitingPhoneNumber -> AuthStateDto(
                state = authState.name,
                timestamp = authState.timestamp,
            )
            is AuthState.WaitingCode -> AuthStateDto(
                state = authState.name,
                phoneNumber = authState.phoneNumber,
                codeChannel = authState.codeChannel,
                nextCodeChannel = authState.nextCodeChannel,
                resendTimeoutSeconds = authState.resendTimeoutSeconds,
                timestamp = authState.timestamp,
            )
            is AuthState.WaitingQr -> AuthStateDto(
                state = authState.name,
                qrLink = authState.qrLink,
                timestamp = authState.timestamp,
            )
            is AuthState.WaitingPassword -> AuthStateDto(
                state = authState.name,
                passwordHint = authState.passwordHint,
                timestamp = authState.timestamp,
            )
            is AuthState.VerifyingAccount, is AuthState.Ready -> AuthStateDto(
                state = authState.name,
                timestamp = authState.timestamp,
            )
            is AuthState.LoggingOut -> AuthStateDto(
                state = authState.name,
                timestamp = authState.timestamp,
                logoutOutcome = "pending",
            )
            is AuthState.LoggedOut -> AuthStateDto(
                state = authState.name,
                timestamp = authState.timestamp,
                logoutOutcome = "completed",
            )
            is AuthState.LogoutFailed -> AuthStateDto(
                state = authState.name,
                errorMessage = authState.errorMessage,
                timestamp = authState.timestamp,
                logoutOutcome = if (authState.timedOut) "timedOut" else "failed",
            )
            is AuthState.Error -> AuthStateDto(
                state = authState.name,
                errorMessage = authState.errorMessage,
                timestamp = authState.timestamp,
            )
        }
    }
}
