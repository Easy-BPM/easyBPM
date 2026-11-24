package com.easy.bpm.security

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.beans.factory.annotation.Value
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.CorsConfigurationSource
import org.springframework.web.cors.UrlBasedCorsConfigurationSource
import org.springframework.security.config.Customizer
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.authentication.dao.DaoAuthenticationProvider
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.http.HttpMethod
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoders
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter

@Configuration
@EnableMethodSecurity
class SecurityConfig(
    private val userDetailsService: AppUserDetailsService,
    private val jwtAuthenticationFilter: JwtAuthenticationFilter,
    private val apiClientAuthenticationFilter: ApiClientAuthenticationFilter,
    private val oidcJwtAuthenticationConverter: OidcJwtAuthenticationConverter,
    private val authenticationProperties: ExternalAuthenticationProperties,
    @Value("\${easybpm.security.enabled:true}") private val securityEnabled: Boolean
) {

    @Bean
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        val objectMapper = ObjectMapper()

        if (!securityEnabled) {
            http
                .csrf { it.disable() }
                .cors(Customizer.withDefaults())
                .authorizeHttpRequests { it.anyRequest().permitAll() }
            return http.build()
        }

        http
            .csrf { it.disable() }
            .cors(Customizer.withDefaults())
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .exceptionHandling {
                it.authenticationEntryPoint { _, response, _ ->
                    response.status = HttpServletResponse.SC_UNAUTHORIZED
                    response.contentType = "application/json"
                    response.writer.write(objectMapper.writeValueAsString(mapOf("status" to 401, "error" to "Unauthorized")))
                }
                it.accessDeniedHandler { _, response, _ ->
                    response.status = HttpServletResponse.SC_FORBIDDEN
                    response.contentType = "application/json"
                    response.writer.write(objectMapper.writeValueAsString(mapOf("status" to 403, "error" to "Forbidden")))
                }
            }
            .authorizeHttpRequests {
                it.requestMatchers("/auth/**", "/actuator/**", "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                it.requestMatchers("/admin/maintenance/**").hasAuthority(AppPermissions.ACCESS_BPM_ADMIN)
                it.requestMatchers(HttpMethod.GET, "/admin/api-clients", "/admin/api-clients/*", "/admin/api-clients/*/audit")
                    .hasAnyAuthority(AppPermissions.VIEW_API_CLIENTS, AppPermissions.MANAGE_API_CLIENTS)
                it.requestMatchers("/admin/api-clients/**").hasAuthority(AppPermissions.MANAGE_API_CLIENTS)
                it.requestMatchers(HttpMethod.GET, "/admin/users").hasAnyAuthority(AppPermissions.VIEW_USERS, AppPermissions.MANAGE_USERS)
                it.requestMatchers("/admin/users/**").hasAuthority(AppPermissions.MANAGE_USERS)
                it.requestMatchers(HttpMethod.POST, "/admin/users").hasAuthority(AppPermissions.MANAGE_USERS)
                it.requestMatchers(HttpMethod.GET, "/admin/groups", "/admin/groups/*/users").hasAnyAuthority(AppPermissions.VIEW_GROUPS, AppPermissions.MANAGE_GROUPS)
                it.requestMatchers("/admin/groups/**").hasAuthority(AppPermissions.MANAGE_GROUPS)
                it.requestMatchers(HttpMethod.POST, "/admin/groups").hasAuthority(AppPermissions.MANAGE_GROUPS)
                it.requestMatchers(HttpMethod.GET, "/admin/secrets").hasAnyAuthority(AppPermissions.VIEW_SECRETS, AppPermissions.MANAGE_SECRETS)
                it.requestMatchers("/admin/secrets/**").hasAuthority(AppPermissions.MANAGE_SECRETS)
                it.requestMatchers(HttpMethod.POST, "/admin/secrets").hasAuthority(AppPermissions.MANAGE_SECRETS)
                it.requestMatchers(HttpMethod.GET, "/secrets/available").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN,
                    AppPermissions.ACCESS_BPM_MODELER
                )
                it.requestMatchers("/ai/credentials/**").hasAnyAuthority(AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_BPM_MODELER)
                it.requestMatchers("/decision-executions", "/decision-executions/**").hasAuthority(AppPermissions.ACCESS_BPM_ADMIN)
                it.requestMatchers("/decisions", "/decisions/**").hasAnyAuthority(AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_BPM_MODELER)
                it.requestMatchers("/extensions", "/extensions/**").hasAnyAuthority(AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_BPM_MODELER)
                it.requestMatchers("/code-tasks/**").hasAnyAuthority(AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_BPM_MODELER)
                it.requestMatchers(HttpMethod.POST, "/agent-processes/simulate").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN,
                    AppPermissions.ACCESS_BPM_MODELER
                )
                it.requestMatchers("/incidents/**").hasAuthority(AppPermissions.ACCESS_BPM_ADMIN)
                it.requestMatchers(HttpMethod.GET, "/api/documents/**").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_PROCESS_PORTAL, AppPermissions.ACCESS_BPM_MODELER,
                    ApiScopes.authority(ApiScopes.DOCUMENTS_READ)
                )
                it.requestMatchers("/api/documents/**").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_PROCESS_PORTAL, AppPermissions.ACCESS_BPM_MODELER,
                    ApiScopes.authority(ApiScopes.DOCUMENTS_WRITE)
                )
                it.requestMatchers(HttpMethod.GET, "/tasks/**").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_PROCESS_PORTAL,
                    ApiScopes.authority(ApiScopes.TASKS_READ)
                )
                it.requestMatchers(HttpMethod.POST, "/tasks/search", "/tasks/sla/summary").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_PROCESS_PORTAL,
                    ApiScopes.authority(ApiScopes.TASKS_READ)
                )
                it.requestMatchers("/tasks/**").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_PROCESS_PORTAL,
                    ApiScopes.authority(ApiScopes.TASKS_WRITE)
                )
                it.requestMatchers(HttpMethod.GET, "/forms/**").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_PROCESS_PORTAL, AppPermissions.ACCESS_BPM_MODELER,
                    ApiScopes.authority(ApiScopes.FORMS_READ)
                )
                it.requestMatchers("/forms/**").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_PROCESS_PORTAL, AppPermissions.ACCESS_BPM_MODELER,
                    ApiScopes.authority(ApiScopes.FORMS_WRITE)
                )
                it.requestMatchers(HttpMethod.GET, "/processes/**").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_PROCESS_PORTAL, AppPermissions.ACCESS_BPM_MODELER,
                    ApiScopes.authority(ApiScopes.PROCESSES_READ)
                )
                it.requestMatchers(HttpMethod.POST, "/processes/messages").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_PROCESS_PORTAL, AppPermissions.ACCESS_BPM_MODELER,
                    ApiScopes.authority(ApiScopes.MESSAGES_PUBLISH)
                )
                it.requestMatchers("/processes/**").hasAnyAuthority(
                    AppPermissions.ACCESS_BPM_ADMIN, AppPermissions.ACCESS_PROCESS_PORTAL, AppPermissions.ACCESS_BPM_MODELER,
                    ApiScopes.authority(ApiScopes.PROCESSES_WRITE)
                )
                it.anyRequest().authenticated()
            }

        if (authenticationProperties.isOidcEnabled()) {
            http.oauth2ResourceServer { oauth2 ->
                val resolver = DefaultBearerTokenResolver()
                oauth2.bearerTokenResolver { request ->
                    if (ApiClientCredential.isNativeBearer(request.getHeader("Authorization"))) null else resolver.resolve(request)
                }
                oauth2.jwt { jwt ->
                    jwt.decoder(oidcJwtDecoder())
                    jwt.jwtAuthenticationConverter(oidcJwtAuthenticationConverter)
                }
            }
            http.addFilterBefore(apiClientAuthenticationFilter, BearerTokenAuthenticationFilter::class.java)
        } else {
            http
                .authenticationProvider(authenticationProvider())
                .addFilterBefore(apiClientAuthenticationFilter, UsernamePasswordAuthenticationFilter::class.java)
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter::class.java)
        }

        return http.build()
    }

    private fun oidcJwtDecoder(): NimbusJwtDecoder {
        val issuerUri = authenticationProperties.oidc.issuerUri.trim()
        require(issuerUri.isNotEmpty()) {
            "easybpm.authentication.oidc.issuer-uri is required when OIDC authentication is enabled"
        }
        val jwkSetUri = authenticationProperties.oidc.jwkSetUri.trim()
        val decoder = if (jwkSetUri.isBlank()) {
            JwtDecoders.fromIssuerLocation(issuerUri) as NimbusJwtDecoder
        } else {
            NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build()
        }
        val issuerValidator = JwtValidators.createDefaultWithIssuer(issuerUri)
        val audience = authenticationProperties.oidc.audience.trim()
        if (audience.isBlank()) {
            decoder.setJwtValidator(issuerValidator)
        } else {
            decoder.setJwtValidator(DelegatingOAuth2TokenValidator(issuerValidator, audienceValidator(audience)))
        }
        return decoder
    }

    private fun audienceValidator(audience: String): OAuth2TokenValidator<Jwt> =
        OAuth2TokenValidator { jwt ->
            if (jwt.audience.contains(audience)) {
                OAuth2TokenValidatorResult.success()
            } else {
                OAuth2TokenValidatorResult.failure(
                    OAuth2Error(
                        "invalid_token",
                        "The required audience '$audience' is missing",
                        null
                    )
                )
            }
        }

    @Bean
    fun authenticationProvider(): DaoAuthenticationProvider {
        val provider = DaoAuthenticationProvider()
        provider.setUserDetailsService(userDetailsService)
        provider.setPasswordEncoder(passwordEncoder())
        return provider
    }

    @Bean
    fun authenticationManager(authenticationConfiguration: AuthenticationConfiguration): AuthenticationManager {
        return authenticationConfiguration.authenticationManager
    }

    @Bean
    fun passwordEncoder(): PasswordEncoder = BCryptPasswordEncoder()

    @Bean
    fun corsConfigurationSource(): CorsConfigurationSource {
        val configuration = CorsConfiguration()
        configuration.allowedOriginPatterns = listOf(
            "http://localhost:*",
            "http://127.0.0.1:*"
        )
        configuration.allowedMethods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
        configuration.allowedHeaders = listOf("Authorization", "Content-Type", "Accept", "Origin", "X-Requested-With", "If-Match", "X-Correlation-ID")
        configuration.exposedHeaders = listOf("Authorization", "ETag", "Location", "X-Correlation-ID")
        configuration.allowCredentials = true

        val source = UrlBasedCorsConfigurationSource()
        source.registerCorsConfiguration("/**", configuration)
        return source
    }
}


