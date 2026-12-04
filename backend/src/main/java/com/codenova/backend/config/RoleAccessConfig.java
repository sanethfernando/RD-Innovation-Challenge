package com.codenova.backend.config;

import com.codenova.backend.auth.AuthService;
import com.codenova.backend.entity.UserRole;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Role-based access to the two workspaces. */
@Configuration
public class RoleAccessConfig implements WebMvcConfigurer {

    /** Looked up lazily so web-layer tests without the auth service still start. */
    private final ObjectProvider<AuthService> auth;

    public RoleAccessConfig(ObjectProvider<AuthService> auth) {
        this.auth = auth;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(only(UserRole.APPLICANT)).addPathPatterns("/api/applicant/**");
        registry.addInterceptor(only(UserRole.RECRUITER)).addPathPatterns("/api/recruiter/**");
    }

    private HandlerInterceptor only(UserRole role) {
        return new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (!"OPTIONS".equals(request.getMethod())) {
                    auth.ifAvailable(service -> service.requireRole(request.getHeader(HttpHeaders.AUTHORIZATION), role));
                }
                return true;
            }
        };
    }
}
