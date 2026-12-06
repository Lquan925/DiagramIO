package com.diagramio.api.http;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.diagramio.config.HttpBodyProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;

class HttpBodyLimitFilterTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private LimitedServletInputStream stream(String text, long limit) {
        return new LimitedServletInputStream(new DelegatingServletInputStream(
                new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8))), limit);
    }

    @Test void rejectsKnownLengthWithoutOpeningStreamOrCallingChain() throws Exception {
        MockHttpServletRequest request = spy(new MockHttpServletRequest("POST", "/api/v1/auth/login"));
        doReturn((long) Integer.MAX_VALUE + 100).when(request).getContentLengthLong();
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        new HttpBodyLimitFilter(8, mapper).doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(mapper.readTree(response.getContentAsString()).path("status").asInt()).isEqualTo(413);
        verify(request, never()).getInputStream();
        verifyNoInteractions(chain);
    }

    @Test void exactBoundaryAndRepeatedEofAreAllowed() throws Exception {
        var input = stream("1234", 4);
        assertThat(new String(input.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("1234");
        assertThat(input.read()).isEqualTo(-1);
        assertThat(input.read(new byte[2], 0, 0)).isZero();
        assertThat(input.isFinished()).isTrue();
    }

    @Test void singleByteOverflowRemainsRejected() throws Exception {
        var input = stream("12345", 4);
        for (int i = 0; i < 4; i++) assertThat(input.read()).isNotEqualTo(-1);
        assertThatThrownBy(input::read).isInstanceOf(BodyLimitExceededException.class);
        assertThatThrownBy(input::read).isInstanceOf(BodyLimitExceededException.class);
    }

    @Test void bulkReadNeverRequestsMoreThanRemainingPlusOne() throws Exception {
        ServletInputStream raw = spy(new DelegatingServletInputStream(new ByteArrayInputStream(new byte[100])));
        var input = new LimitedServletInputStream(raw, 4);
        assertThatThrownBy(() -> input.read(new byte[100], 0, 100)).isInstanceOf(BodyLimitExceededException.class);
        verify(raw).read(any(byte[].class), eq(0), eq(5));
    }

    @Test void skipCountsBytesAndCannotBypassLimit() throws Exception {
        var input = stream("12345", 4);
        assertThat(input.skip(-1)).isZero();
        assertThat(input.skip(4)).isEqualTo(4);
        assertThatThrownBy(() -> input.skip(1)).isInstanceOf(BodyLimitExceededException.class);
        assertThat(stream("12", 4).skip(20)).isEqualTo(2);
    }

    @Test void countsUtf8BytesAndAvoidsLongOverflow() throws Exception {
        assertThat(stream("ế", 3).readAllBytes()).hasSize(3);
        assertThatThrownBy(() -> stream("ế", 2).readAllBytes()).isInstanceOf(BodyLimitExceededException.class);
        assertThat(stream("ok", Long.MAX_VALUE).readAllBytes()).hasSize(2);
    }

    @Test void unknownOrUnderstatedLengthStillLimited() throws Exception {
        for (long length : new long[]{-1, 1}) {
            MockHttpServletRequest request = spy(new MockHttpServletRequest("POST", "/api/v1/auth/login"));
            request.setContent("12345".getBytes(StandardCharsets.UTF_8));
            doReturn(length).when(request).getContentLengthLong();
            MockHttpServletResponse response = new MockHttpServletResponse();
            new HttpBodyLimitFilter(4, mapper).doFilter(request, response,
                    (req, res) -> req.getInputStream().readAllBytes());
            assertThat(response.getStatus()).isEqualTo(413);
        }
    }

    @Test void unrelatedIoErrorIsNotChangedTo413() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        assertThatThrownBy(() -> new HttpBodyLimitFilter(4, mapper).doFilter(request,
                new MockHttpServletResponse(), (req, res) -> { throw new IOException("broken connection"); }))
                .isInstanceOf(IOException.class).hasMessage("broken connection");
    }

    @Test void validatesConfigurationAndDefaults() {
        assertThat(new HttpBodyProperties(null).maxRequestBodySize().toBytes()).isEqualTo(8 * 1024 * 1024);
        for (long bytes : new long[]{0, -1}) {
            assertThatThrownBy(() -> new HttpBodyProperties(DataSize.ofBytes(bytes)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
