package com.hackathon.agent.ai.pattern.api;

import com.hackathon.agent.dto.ErrorResponse;
import com.hackathon.agent.dto.PageResponse;
import com.hackathon.agent.exception.ConflictException;
import com.hackathon.agent.ai.pattern.api.FailurePatternDtos.PatternAnalysisResponse;
import com.hackathon.agent.ai.pattern.api.FailurePatternDtos.PatternStepResponse;
import com.hackathon.agent.ai.pattern.api.FailurePatternDtos.StartPatternAnalysisRequest;
import com.hackathon.agent.ai.pattern.model.PatternModel.PatternAnalysisStatus;
import com.hackathon.agent.ai.pattern.service.FailurePatternService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Failure pattern analyses. Always registered, so that clients get a clear answer while the feature is disabled.
 */
@RestController
@RequestMapping("/api/v1/failure-pattern-analyses")
@Tag(name = "Failure pattern analysis", description = "User-triggered, read-only AI agent that explores the recurring failures of a period")
public class FailurePatternController {

    static final String DISABLED = "Failure pattern analysis is disabled; set AGENT_PATTERNS_ENABLED=true to use it";

    private final ObjectProvider<FailurePatternService> service;

    public FailurePatternController(ObjectProvider<FailurePatternService> service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Start a pattern analysis", description = "Queues an analysis of the failures of the period and "
            + "returns it; it runs in the background. A repeated request for the period of the running analysis returns it.")
    @ApiResponse(responseCode = "400", description = "Invalid period, date range, namespace or pipeline name",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "409", description = "Feature or AI disabled, or another analysis is running",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "429", description = "The daily AI quota is exhausted",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public PatternAnalysisResponse start(@RequestBody StartPatternAnalysisRequest request) {
        return service().start(request);
    }

    @GetMapping("/{analysisId}")
    @Operation(summary = "Get a pattern analysis", description = "Status and, when finished, the report.")
    @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public PatternAnalysisResponse get(@PathVariable long analysisId) {
        return service().get(analysisId);
    }

    @GetMapping("/{analysisId}/steps")
    @Operation(summary = "Pattern analysis agent steps", description = "Every step of the agent in order: the tool it chose, "
            + "its sanitized arguments and result, refusals and failures, and the final report.")
    @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public List<PatternStepResponse> steps(@PathVariable long analysisId) {
        return service().steps(analysisId);
    }

    @GetMapping
    @Operation(summary = "List pattern analyses", description = "Paginated, newest first; without reports.")
    public PageResponse<PatternAnalysisResponse> list(
            @Parameter(description = "PENDING, RUNNING, COMPLETED or FAILED") @RequestParam(required = false) PatternAnalysisStatus status,
            @ParameterObject @PageableDefault(size = 10, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        return service().list(status, pageable);
    }

    private FailurePatternService service() {
        FailurePatternService available = service.getIfAvailable();
        if (available == null) {
            throw new ConflictException(DISABLED);
        }
        return available;
    }
}
