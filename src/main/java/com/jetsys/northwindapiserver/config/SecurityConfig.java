package com.jetsys.northwindapiserver.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jetsys.northwindapiserver.security.AppUserDetailsService;
import com.jetsys.northwindapiserver.security.JwtAuthFilter;
import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.RequestMatcher;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

	private final JwtAuthFilter jwtAuthFilter;
	private final ObjectMapper objectMapper = new ObjectMapper();

	public SecurityConfig(JwtAuthFilter jwtAuthFilter) {
		this.jwtAuthFilter = jwtAuthFilter;
	}


	/**
	 * This is for Prometheus only.  It is to secure the actuator endpoint
	 * @return  SecurityFilterChain The filter chain
	 */
	@Bean
	@Order(1)
	public SecurityFilterChain actuatorFilterChain(HttpSecurity http, DaoAuthenticationProvider authenticationProvider) throws Exception {
		http
				.authenticationProvider(authenticationProvider)
				.securityMatcher(EndpointRequest.toAnyEndpoint())
				.authorizeHttpRequests(authorize -> authorize
						// 1. Requirement: Health is public
						.requestMatchers(EndpointRequest.to("health")).permitAll()

						// 2. Requirement: Prometheus and Info secured via role
						// This handles the "ACTUATOR" to "ROLE_ACTUATOR" mapping automatically
						.requestMatchers(EndpointRequest.to("prometheus", "info", "beans")).hasRole("ACTUATOR")

						// 3. Close the door on any other actuator endpoints you haven't specified
						.anyRequest().denyAll()
				)
				.httpBasic(Customizer.withDefaults())
				.csrf(csrf -> csrf.disable())
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));

		return http.build();
	}


	/**
	 * Dedicated Keycloak bearer token filter chain evaluated at Order(2) when enabled.
	 * Matches requests carrying a Bearer token whose issuer equals the configured Keycloak issuer.
	 *
	 * @param http HTTP security builder
	 * @param keycloakJwtDecoder JWT decoder validating Keycloak JWKS and issuer
	 * @param keycloakJwtAuthenticationConverter Converter mapping Keycloak roles to ROLE_ authorities
	 * @param expectedIssuer Expected Keycloak issuer claim
	 * @return SecurityFilterChain The Keycloak bearer filter chain
	 */
	@Bean
	@Order(2)
	@ConditionalOnProperty(prefix = "app.security.keycloak", name = "enabled", havingValue = "true")
	public SecurityFilterChain keycloakBearerChain(
			HttpSecurity http,
			JwtDecoder keycloakJwtDecoder,
			JwtAuthenticationConverter keycloakJwtAuthenticationConverter,
			@Value("${app.security.keycloak.issuer}") String expectedIssuer) throws Exception {

		// Route only Bearer tokens matching the expected Keycloak issuer into this chain		
		http
				.securityMatcher(keycloakJwtIssuerMatcher(expectedIssuer))
				.csrf(abstractHttpConfigurer -> abstractHttpConfigurer.disable())
				.sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.authorizeHttpRequests(auth -> auth
						.anyRequest().authenticated()
				)
				.oauth2ResourceServer(oauth2 -> oauth2
						.jwt(jwt -> jwt
								.decoder(keycloakJwtDecoder)
								.jwtAuthenticationConverter(keycloakJwtAuthenticationConverter)
						)
				);

		return http.build();
	}



	@Bean
	@Order(3)
	SecurityFilterChain apiChain(HttpSecurity http, DaoAuthenticationProvider authenticationProvider) throws Exception {
		http
				.authenticationProvider(authenticationProvider)
				.csrf(csrf -> csrf.disable())
				.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.authorizeHttpRequests(auth -> auth
						.requestMatchers("/error").permitAll()
						.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
						.requestMatchers("/auth/login").permitAll()
						.requestMatchers("/api/v1/**").authenticated()
						.requestMatchers(
								"/v3/api-docs/**",
								"/v3/api-docs.yaml",
								"/swagger-ui/**",
								"/swagger-ui.html"
						).permitAll()
						.anyRequest().denyAll()
				)
				.addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class)
				.httpBasic(httpBasic -> httpBasic.disable())
				.formLogin(form -> form.disable());

		return http.build();
	}


	/**
	 * Builds the Keycloak JwtDecoder using jwk-set-uri and explicit issuer validation.
	 */
	@Bean
	@ConditionalOnProperty(prefix = "app.security.keycloak", name = "enabled", havingValue = "true")
	public JwtDecoder keycloakJwtDecoder(
			@Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String jwkSetUri,
			@Value("${app.security.keycloak.issuer}") String expectedIssuer) {

		NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
		OAuth2TokenValidator<Jwt> issuerValidator = JwtValidators.createDefaultWithIssuer(expectedIssuer);
		OAuth2TokenValidator<Jwt> combinedValidator = new DelegatingOAuth2TokenValidator<>(
				JwtValidators.createDefault(),
				issuerValidator
		);
		decoder.setJwtValidator(combinedValidator);
		return decoder;
	}



	/**
	 * Converts Keycloak realm_access roles (and optional client roles) into ROLE_-prefixed Spring authorities.
	 */
	@Bean
	@ConditionalOnProperty(prefix = "app.security.keycloak", name = "enabled", havingValue = "true")
	public JwtAuthenticationConverter keycloakJwtAuthenticationConverter(
			@Value("${app.security.keycloak.client-id:}") String clientId) {

		JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
		converter.setJwtGrantedAuthoritiesConverter(jwt -> {
			Set<GrantedAuthority> authorities = new LinkedHashSet<>();

			// Map Keycloak realm roles from realm_access.roles
			Map<String, Object> realmAccess = jwt.getClaim("realm_access");
			if (realmAccess != null && realmAccess.get("roles") instanceof Collection<?> roles) {
				for (Object role : roles) {
					if (role instanceof String r && !r.isBlank()) {
						authorities.add(new SimpleGrantedAuthority("ROLE_" + r.toUpperCase(Locale.ROOT)));
					}
				}
			}


			// Optionally map client roles from resource_access.<clientId>.roles
			if (clientId != null && !clientId.isBlank()) {
				Map<String, Object> resourceAccess = jwt.getClaim("resource_access");
				if (resourceAccess != null && resourceAccess.get(clientId) instanceof Map<?, ?> clientMap) {
					if (clientMap.get("roles") instanceof Collection<?> clientRoles) {
						for (Object role : clientRoles) {
							if (role instanceof String r && !r.isBlank()) {
								authorities.add(new SimpleGrantedAuthority("ROLE_" + r.toUpperCase(Locale.ROOT)));
							}
						}
					}
				}
			}

			return authorities;
		});
		return converter;
	}



	/**
	 * Matches Bearer tokens whose unverified payload contains the expected Keycloak issuer claim.
	 */
	private RequestMatcher keycloakJwtIssuerMatcher(String expectedIssuer) {
		return request -> {
			String auth = request.getHeader("Authorization");
			if (auth == null || !auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
				return false;
			}
			String token = auth.substring(7).trim();
			String[] parts = token.split("\\.");
			if (parts.length != 3) {
				return false;
			}
			try {
				byte[] decoded = Base64.getUrlDecoder().decode(parts[1]);
				JsonNode payload = objectMapper.readTree(new String(decoded, StandardCharsets.UTF_8));
				JsonNode issNode = payload.get("iss");
				return issNode != null && issNode.isTextual() && expectedIssuer.equals(issNode.asText());
			} catch (Exception ex) {
				return false;
			}
		};
	}

	

	// This stops JwtAuthFilter from jumping into the Actuator chain
	@Bean
	public FilterRegistrationBean<JwtAuthFilter> jwtFilterRegistration(JwtAuthFilter filter) {
		FilterRegistrationBean<JwtAuthFilter> registration = new FilterRegistrationBean<>(filter);
		registration.setEnabled(false); // Keeps it out of the global filter list
		return registration;
	}

	@Bean
	public PasswordEncoder passwordEncoder() {
		return new BCryptPasswordEncoder();
	}

	@Bean
	public DaoAuthenticationProvider authenticationProvider(
			AppUserDetailsService userDetailsService,
			PasswordEncoder passwordEncoder) {
		DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);
		provider.setPasswordEncoder(passwordEncoder);
		return provider;
	}

	@Bean
	public AuthenticationManager authenticationManager(
			AuthenticationConfiguration config) throws Exception {
		return config.getAuthenticationManager();
	}

}

