package dev.telegrammcp.server.security

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Refuses percent-encoded paths. No route needs one, and the two sides read it
 * differently: the filters of this chain compare the raw path, while Spring
 * authorizes and routes the decoded one. `/%6dcp` would reach the MCP endpoint
 * without the session ownership, Origin and Host checks written for `/mcp`.
 */
class EncodedPathFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        if ('%' in request.requestURI) {
            // Not sendError: its internal dispatch to /error is denied and turns this into a 403.
            response.status = HttpServletResponse.SC_BAD_REQUEST
            return
        }
        filterChain.doFilter(request, response)
    }
}
