package com.diagramio.infrastructure.datasource;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Cấu hình định tuyến DataSource Primary / Read Replica và vai trò CQRS của instance.
 *
 * <p>Ví dụ biến môi trường:
 * <ul>
 *   <li>{@code APP_CQRS_ROLE=command|query|all}</li>
 *   <li>{@code APP_DATASOURCE_REPLICA_ENABLED=true}</li>
 *   <li>{@code SPRING_DATASOURCE_REPLICA_URL=jdbc:postgresql://postgres-replica:5432/diagram_multi}</li>
 * </ul>
 */
@ConfigurationProperties(prefix = "app.datasource")
public class DataSourceRoutingProperties {

    private Replica replica = new Replica();
    private List<String> forcePrimaryPathPrefixes = List.of("/api/v1/exports");

    public Replica getReplica() {
        return replica;
    }

    public void setReplica(Replica replica) {
        this.replica = replica == null ? new Replica() : replica;
    }

    public List<String> getForcePrimaryPathPrefixes() {
        return forcePrimaryPathPrefixes;
    }

    public void setForcePrimaryPathPrefixes(List<String> forcePrimaryPathPrefixes) {
        this.forcePrimaryPathPrefixes = forcePrimaryPathPrefixes == null ? List.of() : List.copyOf(forcePrimaryPathPrefixes);
    }

    public static class Replica {

        private boolean enabled = false;
        private String url = "";
        private String username = "";
        private String password = "";
        private int maximumPoolSize = 5;
        private int minimumIdle = 1;
        private long connectionTimeoutMs = 3000L;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url == null ? "" : url;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username == null ? "" : username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password == null ? "" : password;
        }

        public int getMaximumPoolSize() {
            return maximumPoolSize;
        }

        public void setMaximumPoolSize(int maximumPoolSize) {
            this.maximumPoolSize = maximumPoolSize;
        }

        public int getMinimumIdle() {
            return minimumIdle;
        }

        public void setMinimumIdle(int minimumIdle) {
            this.minimumIdle = minimumIdle;
        }

        public long getConnectionTimeoutMs() {
            return connectionTimeoutMs;
        }

        public void setConnectionTimeoutMs(long connectionTimeoutMs) {
            this.connectionTimeoutMs = connectionTimeoutMs;
        }
    }
}
