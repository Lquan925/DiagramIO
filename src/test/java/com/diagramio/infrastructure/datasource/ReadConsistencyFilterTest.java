package com.diagramio.infrastructure.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ReadConsistencyFilterTest {

    @AfterEach
    void tearDown() {
        DataSourceContextHolder.clear();
    }

    @Test
    void forcesPrimaryForExportStatusPathAndCleansUpAfterRequest() throws ServletException, IOException {
        ReadConsistencyFilter filter = new ReadConsistencyFilter(new DataSourceRoutingProperties());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/exports/job-123");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean observedForcePrimary = new AtomicBoolean(false);

        filter.doFilter(request, response, (req, res) ->
                observedForcePrimary.set(DataSourceContextHolder.isForcePrimary()));

        assertThat(observedForcePrimary.get()).isTrue();
        assertThat(DataSourceContextHolder.isForcePrimary()).isFalse();
    }

    @Test
    void forcesPrimaryWhenHeaderPreferenceIsPrimary() throws ServletException, IOException {
        ReadConsistencyFilter filter = new ReadConsistencyFilter(new DataSourceRoutingProperties());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/diagrams");
        request.addHeader(ReadConsistencyFilter.READ_PREFERENCE_HEADER, "primary");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean observedForcePrimary = new AtomicBoolean(false);

        filter.doFilter(request, response, (req, res) ->
                observedForcePrimary.set(DataSourceContextHolder.isForcePrimary()));

        assertThat(observedForcePrimary.get()).isTrue();
        assertThat(DataSourceContextHolder.isForcePrimary()).isFalse();
    }

    @Test
    void allowsReplicaForNormalDiagramQueryPath() throws ServletException, IOException {
        ReadConsistencyFilter filter = new ReadConsistencyFilter(new DataSourceRoutingProperties());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/diagrams");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean observedForcePrimary = new AtomicBoolean(true);

        filter.doFilter(request, response, (req, res) ->
                observedForcePrimary.set(DataSourceContextHolder.isForcePrimary()));

        assertThat(observedForcePrimary.get()).isFalse();
        assertThat(DataSourceContextHolder.isForcePrimary()).isFalse();
    }

    @Test
    void clearsThreadLocalEvenWhenDownstreamThrows() {
        ReadConsistencyFilter filter = new ReadConsistencyFilter(new DataSourceRoutingProperties());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/exports/job-456");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            assertThat(DataSourceContextHolder.isForcePrimary()).isTrue();
            throw new ServletException("downstream error");
        })).isInstanceOf(ServletException.class);

        assertThat(DataSourceContextHolder.isForcePrimary()).isFalse();
    }
}
