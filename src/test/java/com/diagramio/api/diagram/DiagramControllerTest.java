package com.diagramio.api.diagram;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.diagramio.api.GlobalExceptionHandler;
import com.diagramio.config.SecurityConfig;
import com.diagramio.domain.access.Caller;
import com.diagramio.domain.access.ShareRole;
import com.diagramio.domain.diagram.CreateDiagramCommand;
import com.diagramio.domain.diagram.DeleteDiagramCommand;
import com.diagramio.domain.diagram.Diagram;
import com.diagramio.domain.diagram.DiagramCommandService;
import com.diagramio.domain.diagram.DiagramCursor;
import com.diagramio.domain.diagram.DiagramCursorPage;
import com.diagramio.domain.diagram.DiagramData;
import com.diagramio.domain.diagram.DiagramPage;
import com.diagramio.domain.diagram.DiagramQueryService;
import com.diagramio.domain.diagram.DiagramSummary;
import com.diagramio.domain.diagram.DiagramType;
import com.diagramio.domain.diagram.OwnerDiagramsCursorQuery;
import com.diagramio.domain.diagram.OwnerDiagramsQuery;
import com.diagramio.domain.diagram.PublicDiagramsCursorQuery;
import com.diagramio.domain.diagram.PublicDiagramsQuery;
import com.diagramio.domain.diagram.UpdateDiagramCommand;
import com.diagramio.domain.exception.DiagramNotFoundException;
import com.diagramio.domain.exception.ForbiddenException;
import com.diagramio.domain.exception.OptimisticLockConflictException;
import com.diagramio.domain.share.ShareService;
import com.diagramio.infrastructure.security.JwtTokenProvider;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(DiagramController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class})
class DiagramControllerTest {

    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID DIAGRAM_ID = UUID.randomUUID();
    // data gửi lên là object JSON; controller chuyển thành chuỗi gọn trước khi xuống domain
    private static final String SENT_DATA = "{\"nodes\":[],\"edges\":[]}";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DiagramCommandService commandService;

    @MockitoBean
    private DiagramQueryService queryService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider; // SecurityConfig cần; mặc định coi mọi token là không hợp lệ

    @MockitoBean
    private ShareService shareService; // filter X-Share-Token cần; mặc định coi mọi token là không hợp lệ

    @Test
    void createReturns201ForValidRequest() throws Exception {
        when(commandService.createDiagram(new CreateDiagramCommand("Orders", DiagramType.ERD, USER_ID)))
                .thenReturn(diagram());

        mockMvc.perform(post("/api/v1/diagrams")
                        .with(user(USER_ID.toString()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"Orders","diagramType":"ERD"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "http://localhost/api/v1/diagrams/" + DIAGRAM_ID));

        verifyNoInteractions(queryService);
    }

    @Test
    void createReturns400ForInvalidDiagramType() throws Exception {
        mockMvc.perform(post("/api/v1/diagrams")
                        .with(user(USER_ID.toString()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"Orders","diagramType":"BPMN"}
                                """))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(commandService, queryService);
    }

    @Test
    void updateReturns200ForValidRequest() throws Exception {
        UpdateDiagramCommand expected = new UpdateDiagramCommand(
                DIAGRAM_ID, "Orders", DiagramType.ERD, DiagramData.fromStorage(SENT_DATA),
                false, Caller.user(USER_ID), 1);
        when(commandService.updateDiagram(eq(expected))).thenReturn(diagram());

        mockMvc.perform(put("/api/v1/diagrams/{id}", DIAGRAM_ID)
                        .with(user(USER_ID.toString()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"Orders","diagramType":"ERD","version":1,
                                 "data":{"nodes": [], "edges": []},"isPublic":false}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(DIAGRAM_ID.toString()));

        verifyNoInteractions(queryService);
    }

    @Test
    void updateReturns409ForVersionConflict() throws Exception {
        UpdateDiagramCommand expected = new UpdateDiagramCommand(
                DIAGRAM_ID, "Orders", DiagramType.ERD, DiagramData.fromStorage(SENT_DATA),
                false, Caller.user(USER_ID), 1);
        when(commandService.updateDiagram(eq(expected)))
                .thenThrow(new OptimisticLockConflictException(DIAGRAM_ID, 1, 2));

        mockMvc.perform(put("/api/v1/diagrams/{id}", DIAGRAM_ID)
                        .with(user(USER_ID.toString()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"Orders","diagramType":"ERD","version":1,
                                 "data":{"nodes": [], "edges": []},"isPublic":false}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("Diagram version conflict: requested 1, current 2"));

        verifyNoInteractions(queryService);
    }

    @Test
    void deleteReturns403ForNonOwner() throws Exception {
        doThrow(new ForbiddenException("Only the diagram owner can delete it"))
                .when(commandService).deleteDiagram(new DeleteDiagramCommand(DIAGRAM_ID, Caller.user(USER_ID)));

        mockMvc.perform(delete("/api/v1/diagrams/{id}", DIAGRAM_ID)
                        .with(user(USER_ID.toString())))
                .andExpect(status().isForbidden());

        verifyNoInteractions(queryService);
    }

    @Test
    void getReturns404WhenDiagramDoesNotExist() throws Exception {
        when(queryService.getDiagramById(DIAGRAM_ID, Caller.anonymous()))
                .thenThrow(new DiagramNotFoundException("Diagram not found: " + DIAGRAM_ID));

        mockMvc.perform(get("/api/v1/diagrams/{id}", DIAGRAM_ID))
                .andExpect(status().isNotFound());

        verifyNoInteractions(commandService);
    }

    @Test
    void updateWithEditShareTokenPassesShareCallerWithoutLogin() throws Exception {
        Caller editor = Caller.shareToken(DIAGRAM_ID, ShareRole.EDIT);
        when(shareService.resolveShareToken("edit-token")).thenReturn(Optional.of(editor));
        UpdateDiagramCommand expected = new UpdateDiagramCommand(
                DIAGRAM_ID, "Orders", DiagramType.ERD, DiagramData.fromStorage(SENT_DATA),
                false, editor, 1);
        when(commandService.updateDiagram(eq(expected))).thenReturn(diagram());

        mockMvc.perform(put("/api/v1/diagrams/{id}", DIAGRAM_ID)
                        .header("X-Share-Token", "edit-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"Orders","diagramType":"ERD","version":1,
                                 "data":{"nodes": [], "edges": []},"isPublic":false}
                                """))
                .andExpect(status().isOk());

        verifyNoInteractions(queryService);
    }

    @Test
    void updateWithUnknownShareTokenReturns401() throws Exception {
        mockMvc.perform(put("/api/v1/diagrams/{id}", DIAGRAM_ID)
                        .header("X-Share-Token", "revoked-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"Orders","diagramType":"ERD","version":1,
                                 "data":{"nodes": [], "edges": []},"isPublic":false}
                                """))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(commandService, queryService);
    }

    @Test
    void deleteWithEditShareTokenIsForbidden() throws Exception {
        Caller editor = Caller.shareToken(DIAGRAM_ID, ShareRole.EDIT);
        when(shareService.resolveShareToken("edit-token")).thenReturn(Optional.of(editor));
        doThrow(new ForbiddenException("Only the diagram owner can delete it"))
                .when(commandService).deleteDiagram(new DeleteDiagramCommand(DIAGRAM_ID, editor));

        mockMvc.perform(delete("/api/v1/diagrams/{id}", DIAGRAM_ID)
                        .header("X-Share-Token", "edit-token"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(queryService);
    }

    @Test
    void responseDataIsJsonObject() throws Exception {
        when(queryService.getDiagramById(DIAGRAM_ID, Caller.anonymous())).thenReturn(diagram());

        mockMvc.perform(get("/api/v1/diagrams/{id}", DIAGRAM_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nodes").isArray())
                .andExpect(jsonPath("$.data.edges").isArray());

        verifyNoInteractions(commandService);
    }

    @Test
    void ownerPagePreservesSummaryAndTotals() throws Exception {
        when(queryService.getDiagramsByOwner(new OwnerDiagramsQuery(USER_ID, DiagramType.ERD, "Orders", 1, 2)))
                .thenReturn(new DiagramPage(List.of(summary(false)), 3));
        mockMvc.perform(get("/api/v1/diagrams").with(user(USER_ID.toString()))
                        .param("diagramType", "ERD").param("title", "Orders")
                        .param("page", "1").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].id").value(DIAGRAM_ID.toString()))
                .andExpect(jsonPath("$.content[0].title").value("Orders"))
                .andExpect(jsonPath("$.content[0].diagramType").value("ERD"))
                .andExpect(jsonPath("$.content[0].version").value(1))
                .andExpect(jsonPath("$.content[0].isPublic").value(false))
                .andExpect(jsonPath("$.content[0].ownerId").value(USER_ID.toString()))
                .andExpect(jsonPath("$.content[0].updatedBy").value(USER_ID.toString()))
                .andExpect(jsonPath("$.content[0].createdAt").value("2026-01-01T00:00:00Z"))
                .andExpect(jsonPath("$.content[0].updatedAt").value("2026-01-02T00:00:00Z"))
                .andExpect(jsonPath("$.content[0].data").doesNotExist())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2));

        verifyNoInteractions(commandService);
    }

    @Test
    void emptyOwnerPageRetainsTotal() throws Exception {
        when(queryService.getDiagramsByOwner(new OwnerDiagramsQuery(USER_ID, null, null, 9, 2)))
                .thenReturn(new DiagramPage(List.of(), 3));
        mockMvc.perform(get("/api/v1/diagrams").with(user(USER_ID.toString()))
                        .param("page", "9").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2));

        verifyNoInteractions(commandService);
    }

    @Test
    void publicEmptyPageIsAnonymousAndHasZeroTotalPages() throws Exception {
        when(queryService.getPublicDiagrams(new PublicDiagramsQuery(0, 20)))
                .thenReturn(new DiagramPage(List.of(), 0));
        mockMvc.perform(get("/api/v1/diagrams/public"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.totalPages").value(0));

        verifyNoInteractions(commandService);
    }

    @Test
    void publicPageIsAnonymousAndContainsSummaryMetadataOnly() throws Exception {
        when(queryService.getPublicDiagrams(new PublicDiagramsQuery(0, 20)))
                .thenReturn(new DiagramPage(List.of(summary(true)), 1));
        mockMvc.perform(get("/api/v1/diagrams/public"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].id").value(DIAGRAM_ID.toString()))
                .andExpect(jsonPath("$.content[0].title").value("Orders"))
                .andExpect(jsonPath("$.content[0].diagramType").value("ERD"))
                .andExpect(jsonPath("$.content[0].version").value(1))
                .andExpect(jsonPath("$.content[0].isPublic").value(true))
                .andExpect(jsonPath("$.content[0].ownerId").value(USER_ID.toString()))
                .andExpect(jsonPath("$.content[0].updatedBy").value(USER_ID.toString()))
                .andExpect(jsonPath("$.content[0].createdAt").value("2026-01-01T00:00:00Z"))
                .andExpect(jsonPath("$.content[0].updatedAt").value("2026-01-02T00:00:00Z"))
                .andExpect(jsonPath("$.content[0].data").doesNotExist())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.totalPages").value(1));

        verifyNoInteractions(commandService);
    }

    @Test
    void expiredShareHeaderStillAllowsPublicDiagramRead() throws Exception {
        Diagram publicDiagram = diagram();
        publicDiagram.setPublic(true);
        when(shareService.resolveShareToken("expired-token")).thenReturn(Optional.empty());
        when(queryService.getDiagramById(DIAGRAM_ID, Caller.anonymous())).thenReturn(publicDiagram);

        mockMvc.perform(get("/api/v1/diagrams/{id}", DIAGRAM_ID)
                        .header("X-Share-Token", "expired-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(DIAGRAM_ID.toString()))
                .andExpect(jsonPath("$.isPublic").value(true));

        verifyNoInteractions(commandService);
    }

    @Test
    void expiredShareHeaderKeepsValidJwtOwner() throws Exception {
        when(jwtTokenProvider.parseUserId("owner-jwt")).thenReturn(Optional.of(USER_ID));
        when(shareService.resolveShareToken("expired-token")).thenReturn(Optional.empty());
        when(queryService.getDiagramById(DIAGRAM_ID, Caller.user(USER_ID))).thenReturn(diagram());

        mockMvc.perform(get("/api/v1/diagrams/{id}", DIAGRAM_ID)
                        .header("Authorization", "Bearer owner-jwt")
                        .header("X-Share-Token", "expired-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(DIAGRAM_ID.toString()));

        verifyNoInteractions(commandService);
    }

    @Test
    void expiredShareHeaderDoesNotAllowAnonymousEdit() throws Exception {
        when(shareService.resolveShareToken("expired-token")).thenReturn(Optional.empty());

        mockMvc.perform(put("/api/v1/diagrams/{id}", DIAGRAM_ID)
                        .header("X-Share-Token", "expired-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"Orders","diagramType":"ERD","version":1,
                                 "data":{"nodes":[],"edges":[]}}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        verifyNoInteractions(commandService, queryService);
    }

    @Test
    void ownerCursorPageReturnsHasNextAndEncodedNextCursorWithoutTotals() throws Exception {
        DiagramSummary item = summary(false);
        DiagramCursor next = DiagramCursor.from(item);
        when(queryService.getDiagramsByOwnerCursor(
                new OwnerDiagramsCursorQuery(USER_ID, DiagramType.ERD, "Orders", null, 1)))
                .thenReturn(new DiagramCursorPage(List.of(item), true, next));

        mockMvc.perform(get("/api/v1/diagrams").with(user(USER_ID.toString()))
                        .param("diagramType", "ERD")
                        .param("title", "Orders")
                        .param("pagination", "cursor")
                        .param("size", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].id").value(DIAGRAM_ID.toString()))
                .andExpect(jsonPath("$.content[0].data").doesNotExist())
                .andExpect(jsonPath("$.size").value(1))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.nextCursor").value(next.encode()))
                .andExpect(jsonPath("$.page").doesNotExist())
                .andExpect(jsonPath("$.totalElements").doesNotExist())
                .andExpect(jsonPath("$.totalPages").doesNotExist());

        verifyNoInteractions(commandService);
    }

    @Test
    void ownerCursorLastPageOmitsNextCursorAndUsesPassedCursor() throws Exception {
        DiagramCursor incoming = new DiagramCursor(Instant.parse("2026-01-03T00:00:00Z"), DIAGRAM_ID);
        when(queryService.getDiagramsByOwnerCursor(
                new OwnerDiagramsCursorQuery(USER_ID, null, null, incoming, 20)))
                .thenReturn(new DiagramCursorPage(List.of(summary(false)), false, null));

        mockMvc.perform(get("/api/v1/diagrams").with(user(USER_ID.toString()))
                        .param("cursor", incoming.encode()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());

        verifyNoInteractions(commandService);
    }

    @Test
    void publicCursorPageIsAnonymousAndSupportsCursorParam() throws Exception {
        DiagramSummary item = summary(true);
        DiagramCursor next = DiagramCursor.from(item);
        when(queryService.getPublicDiagramsCursor(new PublicDiagramsCursorQuery(null, 5)))
                .thenReturn(new DiagramCursorPage(List.of(item), true, next));

        mockMvc.perform(get("/api/v1/diagrams/public")
                        .param("cursor", "")
                        .param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].isPublic").value(true))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.nextCursor").value(next.encode()))
                .andExpect(jsonPath("$.totalElements").doesNotExist());

        verifyNoInteractions(commandService);
    }

    @Test
    void cursorValidationAndConflictingParamsReturn400() throws Exception {
        mockMvc.perform(get("/api/v1/diagrams").with(user(USER_ID.toString()))
                        .param("cursor", "bad-cursor!!!"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mockMvc.perform(get("/api/v1/diagrams").with(user(USER_ID.toString()))
                        .param("page", "0")
                        .param("pagination", "cursor"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mockMvc.perform(get("/api/v1/diagrams/public")
                        .param("pagination", "invalid-mode"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mockMvc.perform(get("/api/v1/diagrams/public")
                        .param("pagination", "offset")
                        .param("cursor", ""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        verifyNoInteractions(commandService, queryService);
    }

    private DiagramSummary summary(boolean isPublic) {
        return new DiagramSummary(DIAGRAM_ID, "Orders", DiagramType.ERD, 1, isPublic, USER_ID, USER_ID,
                Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-02T00:00:00Z"));
    }

    private Diagram diagram() {
        return new Diagram(DIAGRAM_ID, "Orders", DiagramType.ERD, DiagramData.EMPTY, 1,
                false, USER_ID, USER_ID, null, null);
    }
}
