package com.sjcit.securestorage;
 
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.io.BufferedReader;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@SpringBootApplication
@EnableAsync
@EnableScheduling
public class SecureStorageApplication {

    private static final Logger log = LoggerFactory.getLogger(SecureStorageApplication.class);

    public static void main(String[] args) {
        loadDotenv();
        SpringApplication app = new SpringApplication(SecureStorageApplication.class);
        app.addInitializers(new DatabaseUrlNormalizerInitializer());
        app.run(args);
    }

    private static void loadDotenv() {
        List<Path> candidatePaths = List.of(
            Paths.get(".env"),
            Paths.get("../.env"),
            Paths.get(System.getProperty("user.dir", "."), ".env"),
            Paths.get(System.getProperty("user.dir", "."), "..", ".env")
        );

        for (Path path : candidatePaths) {
            if (Files.isRegularFile(path)) {
                log.info("Loading environment configuration from {}", path.toAbsolutePath().normalize());
                try (BufferedReader reader = Files.newBufferedReader(path)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        line = line.trim();
                        if (line.isEmpty() || line.startsWith("#")) {
                            continue;
                        }
                        int eqIdx = line.indexOf('=');
                        if (eqIdx > 0) {
                            String key = line.substring(0, eqIdx).trim();
                            String value = line.substring(eqIdx + 1).trim();
                            if ((value.startsWith("\"") && value.endsWith("\"")) ||
                                (value.startsWith("'") && value.endsWith("'"))) {
                                value = value.substring(1, value.length() - 1);
                            }
                            if ("MAIL_PASSWORD".equals(key) && value.contains(" ") && !value.isBlank()) {
                                value = value.replace(" ", "");
                            }
                            if (System.getProperty(key) == null) {
                                System.setProperty(key, value);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.warn("Could not load .env file from {}: {}", path, e.getMessage());
                }
                break;
            }
        }
    }

    /**
     * Intercepts Spring Boot environment before beans/datasources initialize and
     * automatically converts cloud database URLs (e.g. Render, Railway, Supabase)
     * from postgres://user:pass@host:port/db into valid JDBC properties with SSL support.
     */
    private static class DatabaseUrlNormalizerInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

        private static String ensureSslModeIfRemote(String jdbcUrl) {
            if (jdbcUrl == null || jdbcUrl.isBlank()) return jdbcUrl;
            boolean isRemote = jdbcUrl.contains("render.com") ||
                               jdbcUrl.contains(".postgres.") ||
                               jdbcUrl.contains("dpg-") ||
                               jdbcUrl.contains("supabase") ||
                               jdbcUrl.contains("railway") ||
                               jdbcUrl.contains("neon.tech") ||
                               (!jdbcUrl.contains("localhost") && !jdbcUrl.contains("127.0.0.1") && !jdbcUrl.contains("::1"));

            if (isRemote) {
                if (!jdbcUrl.contains("ssl=")) {
                    String separator = jdbcUrl.contains("?") ? "&" : "?";
                    jdbcUrl = jdbcUrl + separator + "ssl=true";
                }
                if (!jdbcUrl.contains("sslmode=")) {
                    String separator = jdbcUrl.contains("?") ? "&" : "?";
                    jdbcUrl = jdbcUrl + separator + "sslmode=require";
                }
            }
            return jdbcUrl;
        }

        @Override
        public void initialize(ConfigurableApplicationContext context) {
            ConfigurableEnvironment env = context.getEnvironment();
            Map<String, Object> overrides = new HashMap<>();

            // 0. Auto-fix Render DB_HOST if short internal name was used externally (e.g. outside Render)
            boolean isRunningInRender = System.getenv("RENDER") != null;
            String rawHost = env.getProperty("DB_HOST");
            if (!isRunningInRender && rawHost != null && rawHost.trim().startsWith("dpg-") && !rawHost.contains(".")) {
                String fixedHost = rawHost.trim() + ".oregon-postgres.render.com";
                overrides.put("DB_HOST", fixedHost);
                System.setProperty("DB_HOST", fixedHost);
                log.info("DatabaseUrlNormalizer: Auto-resolved Render DB_HOST to '{}'", fixedHost);
            }

            String rawDbUrl = env.getProperty("SPRING_DATASOURCE_URL");
            if (rawDbUrl == null || rawDbUrl.isBlank()) {
                rawDbUrl = env.getProperty("DATABASE_URL");
            }
            if (rawDbUrl == null || rawDbUrl.isBlank()) {
                rawDbUrl = env.getProperty("DB_URL");
            }

            if (rawDbUrl != null && !rawDbUrl.isBlank()) {
                rawDbUrl = rawDbUrl.trim();
                try {
                    String cleanUrl = rawDbUrl;
                    if (cleanUrl.startsWith("jdbc:")) {
                        cleanUrl = cleanUrl.substring("jdbc:".length());
                    }

                    if (cleanUrl.startsWith("postgres://") || cleanUrl.startsWith("postgresql://")) {
                        int slashSlash = cleanUrl.indexOf("://");
                        int atIndex = cleanUrl.lastIndexOf('@');

                        String userInfo = null;
                        String hostAndPath = cleanUrl;

                        if (atIndex > slashSlash && slashSlash >= 0) {
                            userInfo = cleanUrl.substring(slashSlash + 3, atIndex);
                            hostAndPath = cleanUrl.substring(atIndex + 1);
                        } else if (cleanUrl.startsWith("postgres://")) {
                            hostAndPath = cleanUrl.substring("postgres://".length());
                        } else if (cleanUrl.startsWith("postgresql://")) {
                            hostAndPath = cleanUrl.substring("postgresql://".length());
                        }

                        if (userInfo != null && userInfo.contains(":")) {
                            int colon = userInfo.indexOf(':');
                            String user = URLDecoder.decode(userInfo.substring(0, colon), StandardCharsets.UTF_8);
                            String pass = URLDecoder.decode(userInfo.substring(colon + 1), StandardCharsets.UTF_8);
                            overrides.put("spring.datasource.username", user);
                            overrides.put("spring.datasource.password", pass);
                            System.setProperty("SPRING_DATASOURCE_USERNAME", user);
                            System.setProperty("SPRING_DATASOURCE_PASSWORD", pass);
                            log.info("DatabaseUrlNormalizer: Extracted cloud database username '{}'", user);
                        }

                        // For Render databases:
                        // Inside Render (RENDER=true), keep the internal private network hostname (dpg-xxx-a) for fast, secure inter-service routing.
                        // Outside Render (e.g. local machine), resolve to the public hostname (.oregon-postgres.render.com).
                        boolean isRunningInRender = System.getenv("RENDER") != null;
                        if (!isRunningInRender && hostAndPath.contains("dpg-") && !hostAndPath.contains(".render.com") && !hostAndPath.contains(".postgres.")) {
                            hostAndPath = hostAndPath.replaceAll("dpg-([a-zA-Z0-9]+)-a", "dpg-$1-a.oregon-postgres.render.com");
                            log.info("DatabaseUrlNormalizer: Auto-resolved Render external hostAndPath: {}", hostAndPath);
                        }

                        String finalJdbcUrl = ensureSslModeIfRemote("jdbc:postgresql://" + hostAndPath);
                        overrides.put("spring.datasource.url", finalJdbcUrl);
                        overrides.put("DB_URL", finalJdbcUrl);
                        overrides.put("SPRING_DATASOURCE_URL", finalJdbcUrl);
                        System.setProperty("SPRING_DATASOURCE_URL", finalJdbcUrl);
                        System.setProperty("DB_URL", finalJdbcUrl);
                        log.info("DatabaseUrlNormalizer: Formatted JDBC connection URL with SSL: {}", finalJdbcUrl);
                    } else if (!rawDbUrl.startsWith("jdbc:")) {
                        String finalJdbcUrl = "jdbc:" + rawDbUrl;
                        if (!isRunningInRender && finalJdbcUrl.contains("dpg-") && !finalJdbcUrl.contains(".render.com") && !finalJdbcUrl.contains(".postgres.")) {
                            finalJdbcUrl = finalJdbcUrl.replaceAll("dpg-([a-zA-Z0-9]+)-a", "dpg-$1-a.oregon-postgres.render.com");
                        }
                        finalJdbcUrl = ensureSslModeIfRemote(finalJdbcUrl);
                        overrides.put("spring.datasource.url", finalJdbcUrl);
                        overrides.put("DB_URL", finalJdbcUrl);
                        overrides.put("SPRING_DATASOURCE_URL", finalJdbcUrl);
                        System.setProperty("SPRING_DATASOURCE_URL", finalJdbcUrl);
                        System.setProperty("DB_URL", finalJdbcUrl);
                        log.info("DatabaseUrlNormalizer: Prepended 'jdbc:' and verified SSL: {}", finalJdbcUrl);
                    } else {
                        // rawDbUrl starts with jdbc:
                        String finalJdbcUrl = rawDbUrl;
                        if (!isRunningInRender && rawDbUrl.contains("dpg-") && !rawDbUrl.contains(".render.com") && !rawDbUrl.contains(".postgres.")) {
                            finalJdbcUrl = rawDbUrl.replaceAll("dpg-([a-zA-Z0-9]+)-a", "dpg-$1-a.oregon-postgres.render.com");
                        }
                        finalJdbcUrl = ensureSslModeIfRemote(finalJdbcUrl);
                        overrides.put("spring.datasource.url", finalJdbcUrl);
                        overrides.put("DB_URL", finalJdbcUrl);
                        overrides.put("SPRING_DATASOURCE_URL", finalJdbcUrl);
                        System.setProperty("SPRING_DATASOURCE_URL", finalJdbcUrl);
                        System.setProperty("DB_URL", finalJdbcUrl);
                        log.info("DatabaseUrlNormalizer: Auto-fixed JDBC URL with Render domain & SSL: {}", finalJdbcUrl);
                    }
                } catch (Exception e) {
                    log.warn("DatabaseUrlNormalizer: Failed to parse URL '{}': {}", rawDbUrl, e.getMessage());
                }
            } else if (rawHost != null && !rawHost.isBlank() && !rawHost.equals("localhost") && !rawHost.equals("127.0.0.1")) {
                // If DB_HOST is set to remote host but rawDbUrl was not provided
                String dbPort = env.getProperty("DB_PORT", "5432");
                String dbName = env.getProperty("DB_NAME", "securestorage");
                String effectiveHost = rawHost.trim().startsWith("dpg-") && !rawHost.contains(".")
                        ? rawHost.trim() + ".oregon-postgres.render.com"
                        : rawHost.trim();
                String finalJdbcUrl = ensureSslModeIfRemote("jdbc:postgresql://" + effectiveHost + ":" + dbPort + "/" + dbName);
                overrides.put("spring.datasource.url", finalJdbcUrl);
                overrides.put("DB_URL", finalJdbcUrl);
                overrides.put("SPRING_DATASOURCE_URL", finalJdbcUrl);
                System.setProperty("SPRING_DATASOURCE_URL", finalJdbcUrl);
                System.setProperty("DB_URL", finalJdbcUrl);
                log.info("DatabaseUrlNormalizer: Constructed remote JDBC URL from DB_HOST with SSL: {}", finalJdbcUrl);
            }

            // Ensure spring.flyway.user and spring.flyway.password are explicitly set if spring.flyway.url is set in environment,
            // or ensure they match datasource credentials.
            String flywayUrl = env.getProperty("spring.flyway.url");
            if (flywayUrl != null && !flywayUrl.isBlank()) {
                String effectiveUser = (String) overrides.get("spring.datasource.username");
                if (effectiveUser == null || effectiveUser.isBlank()) {
                    effectiveUser = env.getProperty("spring.datasource.username");
                }
                if (effectiveUser == null || effectiveUser.isBlank()) {
                    effectiveUser = env.getProperty("DB_USERNAME");
                }
                if (effectiveUser != null && !effectiveUser.isBlank()) {
                    overrides.put("spring.flyway.user", effectiveUser);
                    overrides.put("spring.datasource.username", effectiveUser);
                }

                String effectivePass = (String) overrides.get("spring.datasource.password");
                if (effectivePass == null || effectivePass.isBlank()) {
                    effectivePass = env.getProperty("spring.datasource.password");
                }
                if (effectivePass == null || effectivePass.isBlank()) {
                    effectivePass = env.getProperty("DB_PASSWORD");
                }
                if (effectivePass != null && !effectivePass.isBlank()) {
                    overrides.put("spring.flyway.password", effectivePass);
                    overrides.put("spring.datasource.password", effectivePass);
                }
            }

            if (!overrides.isEmpty()) {
                env.getPropertySources().addFirst(new MapPropertySource("cloudDatabaseNormalizer", overrides));
                log.info("DatabaseUrlNormalizer: Applied high-priority database configuration overrides");
            }
        }
    }
}
