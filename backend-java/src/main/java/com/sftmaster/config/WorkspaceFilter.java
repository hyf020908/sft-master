package com.sftmaster.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** A configured credential map enables private, pre-provisioned user workspaces. */
@Component
public class WorkspaceFilter extends OncePerRequestFilter {
    private final Map<String,String> passwords;
    private static final String OWNER = WorkspaceFilter.class.getName();

    public WorkspaceFilter(ObjectMapper mapper, @Value("${sft.workspace-credentials:{}}") String config) throws IOException {
        passwords = mapper.readValue(config, new TypeReference<Map<String,String>>() {});
        for (var entry : passwords.entrySet()) {
            if (Long.parseLong(entry.getKey()) <= 0 || entry.getValue().isBlank())
                throw new IllegalArgumentException("Invalid workspace credentials");
        }
    }

    public static Long owner() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)
            return (Long) attrs.getRequest().getAttribute(OWNER);
        return null;
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain chain) throws IOException, ServletException {
        if (passwords.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }
        String origin = request.getHeader("Origin");
        if (origin != null && !origin.equals(request.getScheme() + "://" + request.getHeader("Host"))) {
            response.sendError(403);
            return;
        }
        String auth = request.getHeader("Authorization");
        String[] credentials = {};
        if (auth != null && auth.startsWith("Basic ")) {
            try {
                credentials = new String(Base64.getDecoder().decode(auth.substring(6)), StandardCharsets.UTF_8).split(":", 2);
            } catch (IllegalArgumentException ignored) {}
        }
        if (credentials.length != 2 || !passwords.containsKey(credentials[0]) ||
            !MessageDigest.isEqual(passwords.get(credentials[0]).getBytes(StandardCharsets.UTF_8), credentials[1].getBytes(StandardCharsets.UTF_8))) {
            response.setHeader("WWW-Authenticate", "Basic realm=\"SFT workspace\"");
            response.sendError(401);
            return;
        }
        if (request.getServletPath().equals("/api/users") && request.getMethod().equals("POST")) {
            response.sendError(403);
            return;
        }
        String uid = credentials[0];
        request.setAttribute(OWNER, Long.valueOf(uid));
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override public String getHeader(String name) {
                return name.equalsIgnoreCase("X-User-Id") ? uid : super.getHeader(name);
            }
            @Override public Enumeration<String> getHeaders(String name) {
                return name.equalsIgnoreCase("X-User-Id") ? Collections.enumeration(List.of(uid)) : super.getHeaders(name);
            }
        }, response);
    }
}
