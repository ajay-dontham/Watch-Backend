package com.watchparty.backend.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, JwtService jwtService) throws Exception {
        http
                // Browser frontends on other origins: rules come from the CorsConfigurationSource bean (CorsConfig)
                .cors(Customizer.withDefaults())

                // Stateless REST API: no CSRF tokens, no HTTP sessions
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))

                .authorizeHttpRequests(auth -> auth
                        // Sign-up / sign-in, including getting a guest token
                        .requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login", "/api/auth/guest")
                        .permitAll()
                        // These two authenticate with the HttpOnly session cookie, not the access token
                        .requestMatchers(HttpMethod.POST, "/api/auth/refresh", "/api/auth/logout").permitAll()
                        // Uploaded videos: a <video> element cannot send an Authorization header, so the
                        // unguessable video id in the URL (only told to room members) is the key
                        .requestMatchers(HttpMethod.GET, "/api/rooms/*/video/file/*").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api/rooms/*/video/file/*").permitAll()
                        // Uploaded songs: the same, for an <audio> element
                        .requestMatchers(HttpMethod.GET, "/api/rooms/*/music/file/*").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api/rooms/*/music/file/*").permitAll()
                        // Which room a code opens, for the sign-in and join pages before anyone has a
                        // token: its name, host and what is on, never who else is in it. Limited per
                        // address (RoomController)
                        .requestMatchers(HttpMethod.GET, "/api/rooms/*/preview").permitAll()
                        // The address itself: a note that the API is running (HomeController)
                        .requestMatchers(HttpMethod.GET, "/").permitAll()
                        // /error must be public, otherwise unexpected errors (500) are reported as 401
                        .requestMatchers("/actuator/health", "/error").permitAll()
                        // Only "the server is running", without asking the database or Redis: for an
                        // uptime monitor keeping a free host awake without waking the database too
                        .requestMatchers(HttpMethod.GET, "/actuator/health/liveness").permitAll()
                        // WebSocket handshake: the JWT is checked in the STOMP CONNECT frame instead
                        // (browsers cannot send headers on the handshake), see StompAuthChannelInterceptor
                        .requestMatchers("/ws", "/ws/**").permitAll()
                        // Everything else, including /api/rooms/**, needs a user or guest token
                        .anyRequest().authenticated()
                )

                // Return 401 when authentication is required but missing or invalid
                .exceptionHandling(exception -> exception
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))

                // JWT only: no HTTP Basic or form login
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)

                .addFilterBefore(new JwtAuthenticationFilter(jwtService), UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
