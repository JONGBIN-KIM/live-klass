package io.liveklass.enrollment.common.security;

import io.liveklass.enrollment.common.config.LiveklassProperties;
import io.liveklass.enrollment.common.error.ErrorCode;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

    private final LiveklassProperties properties;
    private final SecurityProblemWriter problemWriter;

    public SecurityConfig(
            LiveklassProperties properties,
            SecurityProblemWriter problemWriter
    ) {
        this.properties = properties;
        this.problemWriter = problemWriter;
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        DemoHeaderAuthenticationFilter demoAuthenticationFilter =
                new DemoHeaderAuthenticationFilter(properties, problemWriter);

        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(cache -> cache.disable())
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/", "/index.html", "/assets/**", "/admin/**", "/store/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/classes", "/api/v1/classes/*").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api/v1/classes/*").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, exception) ->
                                problemWriter.write(
                                        request,
                                        response,
                                        ErrorCode.AUTHENTICATION_REQUIRED,
                                        "Authentication is required for this API"
                                ))
                        .accessDeniedHandler((request, response, exception) ->
                                problemWriter.write(
                                        request,
                                        response,
                                        ErrorCode.ACCESS_DENIED,
                                        "The authenticated user cannot access this resource"
                                )))
                .anonymous(Customizer.withDefaults())
                .addFilterBefore(demoAuthenticationFilter, AnonymousAuthenticationFilter.class);

        return http.build();
    }
}
