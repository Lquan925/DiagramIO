package com.diagramio.api.export;

import com.diagramio.api.CurrentUser;
import com.diagramio.domain.access.Caller;
import com.diagramio.domain.export.*;
import java.net.URI;
import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/diagrams")
public class ExportSubmissionController {
    private final ExportSubmissionService service;
    public ExportSubmissionController(ExportSubmissionService service) { this.service=service; }
    public record Request(String format) {}
    public record Accepted(UUID jobId,ExportJobStatus status) {}
    @PostMapping("/{id}/exports")
    @Operation(summary="Create durable asynchronous export (account and VIEW permission required)")
    @ApiResponse(responseCode="202",description="Job, snapshot and outbox durably accepted; rendering is asynchronous")
    public ResponseEntity<Accepted> create(@PathVariable UUID id,@RequestBody(required=false) Request request,
                                          @CurrentUser UUID userId,Caller caller) {
        var job=service.submit(id,caller,ExportFormat.from(request==null?null:request.format()));
        return ResponseEntity.accepted().location(URI.create("/api/v1/exports/"+job.jobId()))
                .body(new Accepted(job.jobId(),job.status()));
    }
}
