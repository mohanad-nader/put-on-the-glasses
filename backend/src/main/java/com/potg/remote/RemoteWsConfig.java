package com.potg.remote;

import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the /api/remote/ws Jakarta WebSocket endpoint on Tomcat's ServerContainer
 * while enforcing the same allowed-origins list configured for CORS.
 */
@Configuration
public class RemoteWsConfig {

    @Bean
    ServletContextInitializer remoteWsEndpointInitializer(
            RemoteBrowserManager manager,
            @Value("${potg.cors.allowed-origins}") String[] allowedOrigins) {
        Set<String> allowed = Arrays.stream(allowedOrigins)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());

        return (ServletContext servletContext) -> {
            // Spring's TomcatStarter runs before Tomcat's WsSci ServletContainerInitializer,
            // so ServerContainer may not exist yet during onStartup. Register via listener if deferred.
            if (registerIfPresent(servletContext, manager, allowed)) {
                return;
            }
            servletContext.addListener(new ServletContextListener() {
                @Override
                public void contextInitialized(ServletContextEvent sce) {
                    registerIfPresent(sce.getServletContext(), manager, allowed);
                }
            });
        };
    }

    private static boolean registerIfPresent(
            ServletContext servletContext, RemoteBrowserManager manager, Set<String> allowed) {
        Object attr = servletContext.getAttribute(ServerContainer.class.getName());
        if (!(attr instanceof ServerContainer container)) {
            return false;
        }
        container.setDefaultMaxTextMessageBufferSize(1024 * 1024);
        container.setDefaultMaxBinaryMessageBufferSize(4 * 1024 * 1024);
        container.setDefaultMaxSessionIdleTimeout(0);

        ServerEndpointConfig.Configurator configurator = new ServerEndpointConfig.Configurator() {
            @Override
            public <T> T getEndpointInstance(Class<T> endpointClass) throws InstantiationException {
                if (endpointClass == RemoteWsEndpoint.class) {
                    return endpointClass.cast(new RemoteWsEndpoint(manager));
                }
                return super.getEndpointInstance(endpointClass);
            }

            @Override
            public boolean checkOrigin(String originHeaderValue) {
                if (allowed.contains("*")) {
                    return true;
                }
                return originHeaderValue == null || allowed.contains(originHeaderValue);
            }
        };

        ServerEndpointConfig endpointConfig = ServerEndpointConfig.Builder
                .create(RemoteWsEndpoint.class, "/api/remote/ws")
                .configurator(configurator)
                .build();
        try {
            container.addEndpoint(endpointConfig);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to register /api/remote/ws WebSocket endpoint", e);
        }
        return true;
    }
}
