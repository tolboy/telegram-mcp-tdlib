package dev.telegrammcp.server.api

import dev.telegrammcp.server.auth.AuthStateDto
import dev.telegrammcp.server.auth.AuthWizardProperties
import dev.telegrammcp.server.auth.AuthState
import dev.telegrammcp.server.auth.CredentialsRequest
import dev.telegrammcp.server.auth.SubmitCodeRequest
import dev.telegrammcp.server.auth.SubmitPasswordRequest
import dev.telegrammcp.server.auth.TelegramAuthOrchestrator
import dev.telegrammcp.server.auth.TelegramAuthStateHolder
import dev.telegrammcp.server.client.TelegramAccountRegistry
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * HTTP API for interactive Telegram authentication.
 *
 * These endpoints support local setup and require a direct loopback request
 * even with an API key or OAuth token. State can contain sensitive QR tokens
 * and password hints. Forwarded requests are not direct loopback.
 */
@RestController
@RequestMapping("/auth")
class TelegramAuthController(
    private val orchestrator: TelegramAuthOrchestrator,
    private val authStateHolder: TelegramAuthStateHolder,
    private val accountRegistry: TelegramAccountRegistry,
    private val authWizard: AuthWizardProperties,
) {

    companion object {
        private const val MAX_API_HASH_LENGTH = 128
        private const val MAX_PHONE_NUMBER_LENGTH = 20
        private const val MAX_AUTH_CODE_LENGTH = 20
        private const val MAX_PASSWORD_LENGTH = 256
        private const val CONFIGURED_LOGIN_REFUSAL =
            "Interactive /auth login is not available for the startup-configured 'default' account; " +
                "its TDLib client was not changed. To sign this account in, stop the server, run " +
                "'telegram-mcp auth --account default' and start the server again. To use other API " +
                "credentials, change the server configuration and restart."
        private const val CONFIGURED_LOGOUT_REFUSAL =
            "Interactive /auth/logout cannot log out the startup-configured 'default' account; " +
                "its TDLib session remains active. Stop the server or revoke the session in " +
                "Telegram > Settings > Devices."
    }

    /**
     * Submit API credentials and optionally a phone number to start auth.
     *
     * If a valid TDLib session already exists on disk, this will transition
     * straight to `ready` without requiring code/QR input.
     *
     * Rejects startup-configured `default` accounts with `409 Conflict`: a login
     * here would detach their live client.
     */
    @PostMapping("/credentials")
    fun submitCredentials(@RequestBody request: CredentialsRequest): ResponseEntity<AuthStateDto> {
        multiAccountConflict()?.let { return it }
        startupConfiguredDefaultConflict(CONFIGURED_LOGIN_REFUSAL)?.let { return it }
        if (request.apiId <= 0 || request.apiHash.isBlank() || request.apiHash.length > MAX_API_HASH_LENGTH) {
            return ResponseEntity.badRequest().body(
                AuthStateDto(
                    state = "error",
                    errorMessage = "apiId must be positive and apiHash must be non-blank (max $MAX_API_HASH_LENGTH chars)",
                    timestamp = java.time.Instant.now(),
                ),
            )
        }

        if (request.phoneNumber != null && request.phoneNumber.length > MAX_PHONE_NUMBER_LENGTH) {
            return ResponseEntity.badRequest().body(
                AuthStateDto(
                    state = "error",
                    errorMessage = "phoneNumber must be at most $MAX_PHONE_NUMBER_LENGTH chars",
                    timestamp = java.time.Instant.now(),
                ),
            )
        }

        orchestrator.initAuth(request.apiId, request.apiHash, request.phoneNumber)

        return ResponseEntity.accepted().body(AuthStateDto.from(authStateHolder.getState()))
    }

    /**
     * Returns the current auth state snapshot.
     * The wizard should poll this endpoint to drive its staged UI.
     */
    @GetMapping("/state")
    fun getState(): AuthStateDto = AuthStateDto.from(authStateHolder.getState())

    /**
     * Request QR-code authentication instead of SMS.
     *
     * Only valid when TDLib is waiting for the phone number (fresh client
     * created via `/auth/credentials` with empty phone). Once the phone has
     * been submitted, TDLib rejects `RequestQrCodeAuthentication` as
     * "unexpected" — in that case the caller should `/auth/logout` + re-submit
     * credentials without a phone instead.
     */
    @PostMapping("/request-qr")
    fun requestQr(): ResponseEntity<AuthStateDto> {
        multiAccountConflict()?.let { return it }
        startupConfiguredDefaultConflict(CONFIGURED_LOGIN_REFUSAL)?.let { return it }
        val current = authStateHolder.getState()
        val qrAllowed = current is AuthState.Idle ||
            current is AuthState.WaitingPhoneNumber ||
            current is AuthState.WaitingQr
        if (!qrAllowed) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(
                AuthStateDto(
                    state = current.name,
                    errorMessage = "QR auth not available in state ${current.name}. " +
                        "Call /auth/logout and re-submit /auth/credentials with empty phone.",
                    timestamp = java.time.Instant.now(),
                ),
            )
        }
        return try {
            orchestrator.requestQr()
            ResponseEntity.ok(AuthStateDto.from(authStateHolder.getState()))
        } catch (e: IllegalStateException) {
            ResponseEntity.status(HttpStatus.CONFLICT).body(
                AuthStateDto(
                    state = current.name,
                    errorMessage = e.message,
                    timestamp = java.time.Instant.now(),
                ),
            )
        }
    }

    /**
     * Submit the login code received via SMS/call.
     */
    @PostMapping("/submit-code")
    fun submitCode(@RequestBody request: SubmitCodeRequest): ResponseEntity<AuthStateDto> {
        multiAccountConflict()?.let { return it }
        if (request.code.isBlank() || request.code.length > MAX_AUTH_CODE_LENGTH) {
            return ResponseEntity.badRequest().body(
                AuthStateDto(
                    state = "error",
                    errorMessage = "code is required (max $MAX_AUTH_CODE_LENGTH chars)",
                    timestamp = java.time.Instant.now(),
                ),
            )
        }

        val accepted = authStateHolder.submitCode(request.code)
        return if (accepted) {
            ResponseEntity.ok(AuthStateDto.from(authStateHolder.getState()))
        } else {
            ResponseEntity.status(HttpStatus.CONFLICT).body(
                AuthStateDto(
                    state = authStateHolder.getState().name,
                    errorMessage = "No pending code request — current state: ${authStateHolder.getState().name}",
                    timestamp = java.time.Instant.now(),
                ),
            )
        }
    }

    /**
     * Submit the 2FA password.
     */
    @PostMapping("/submit-password")
    fun submitPassword(@RequestBody request: SubmitPasswordRequest): ResponseEntity<AuthStateDto> {
        multiAccountConflict()?.let { return it }
        if (request.password.isBlank() || request.password.length > MAX_PASSWORD_LENGTH) {
            return ResponseEntity.badRequest().body(
                AuthStateDto(
                    state = "error",
                    errorMessage = "password is required (max $MAX_PASSWORD_LENGTH chars)",
                    timestamp = java.time.Instant.now(),
                ),
            )
        }

        val accepted = authStateHolder.submitPassword(request.password)
        return if (accepted) {
            ResponseEntity.ok(AuthStateDto.from(authStateHolder.getState()))
        } else {
            ResponseEntity.status(HttpStatus.CONFLICT).body(
                AuthStateDto(
                    state = authStateHolder.getState().name,
                    errorMessage = "No pending password request — current state: ${authStateHolder.getState().name}",
                    timestamp = java.time.Instant.now(),
                ),
            )
        }
    }

    /**
     * Ask Telegram to resend the login code, typically through another channel.
     */
    @PostMapping("/resend-code")
    fun resendCode(): ResponseEntity<AuthStateDto> {
        multiAccountConflict()?.let { return it }
        val state = authStateHolder.getState()
        if (state !is AuthState.WaitingCode) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(
                AuthStateDto(
                    state = state.name,
                    errorMessage = "No code request is pending — current state: ${state.name}",
                    timestamp = java.time.Instant.now(),
                ),
            )
        }
        return try {
            val refusal = orchestrator.resendCode()
            if (refusal != null) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(
                    AuthStateDto(
                        state = authStateHolder.getState().name,
                        errorMessage = refusal,
                        timestamp = java.time.Instant.now(),
                    ),
                )
            }
            ResponseEntity.ok(AuthStateDto.from(authStateHolder.getState()))
        } catch (e: IllegalStateException) {
            ResponseEntity.status(HttpStatus.CONFLICT).body(
                AuthStateDto(
                    state = state.name,
                    errorMessage = e.message ?: "TDLib client is not initialized",
                    timestamp = java.time.Instant.now(),
                ),
            )
        }
    }

    /**
     * Log out from the current interactive TDLib session.
     *
     * Returns `200 OK` with `state: "loggedOut"` and `logoutOutcome: "completed"`
     * only when TDLib completes `LogOut` (`Ok` + `AuthorizationStateClosed`), or
     * `200 OK` with `state: "idle"` and `logoutOutcome: "cancelledLocally"` when
     * cancelling a non-authenticated or in-progress interactive login locally.
     * Rejects startup-configured `default` accounts with `409 Conflict` without
     * resetting their delegate. Returns `502 Bad Gateway` / `504 Gateway Timeout`
     * with `state: "logoutFailed"` when logout fails, times out, or is interrupted
     * so the caller knows to revoke the session manually in Telegram > Settings > Devices.
     */
    @PostMapping("/logout")
    fun logout(): ResponseEntity<AuthStateDto> {
        multiAccountConflict()?.let { return it }
        startupConfiguredDefaultConflict(CONFIGURED_LOGOUT_REFUSAL)?.let { return it }
        return when (val outcome = orchestrator.logout()) {
            is TelegramAuthOrchestrator.LogoutOutcome.Completed ->
                ResponseEntity.ok(AuthStateDto.from(outcome.state))
            is TelegramAuthOrchestrator.LogoutOutcome.CancelledLocally ->
                ResponseEntity.ok(AuthStateDto.from(outcome.state).copy(logoutOutcome = "cancelledLocally"))
            is TelegramAuthOrchestrator.LogoutOutcome.Failed -> {
                val status = if (outcome.state.timedOut) {
                    HttpStatus.GATEWAY_TIMEOUT
                } else {
                    HttpStatus.BAD_GATEWAY
                }
                ResponseEntity.status(status).body(AuthStateDto.from(outcome.state))
            }
        }
    }

    private fun startupConfiguredDefaultConflict(errorMessage: String): ResponseEntity<AuthStateDto>? {
        if (authWizard.enabled) return null
        if (!accountRegistry.isManagedExternally("default")) return null
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
            AuthStateDto(
                state = "configured_account_active",
                errorMessage = errorMessage,
                timestamp = java.time.Instant.now(),
            ),
        )
    }

    private fun multiAccountConflict(): ResponseEntity<AuthStateDto>? {
        if (authWizard.enabled) return null
        if (accountRegistry.labels() == listOf("default")) return null
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
            AuthStateDto(
                state = "named_accounts_configured",
                errorMessage = "Interactive /auth endpoints are disabled when named accounts are configured. " +
                    "Configure each account's TDLib session and secrets before startup.",
                timestamp = java.time.Instant.now(),
            ),
        )
    }
}
