package tw.apflow.invoice;

import jakarta.validation.*;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.security.Principal;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tw.apflow.agent.InvestigationService;
import tw.apflow.job.*;

@RestController
@RequestMapping("/api/invoices")
public class InvoiceController {
    public record Submit(@NotNull @Valid InvoiceData invoice, UUID documentId) {}
    public record UnitFactor(@Positive int lineSeq, @NotNull @Positive @Digits(integer = 13, fraction = 7) BigDecimal factor) {}
    public record Feedback(@NotNull Boolean helpful, @Size(max = 500) String comment) {}
    public record Alias(@Positive int lineSeq, @NotBlank String sku) {}
    public record Approve(@Positive int version, @Size(max = 500) String reason) {}
    public record Reject(@Positive int version, @NotBlank @Size(max = 500) String reason) {}

    private final InvoiceService service;
    private final InvoiceRepository repo;
    private final MigXmlParser parser;
    private final Validator validator;
    private final InvestigationService investigations;
    private final JobRepository jobs;

    public InvoiceController(InvoiceService service, InvoiceRepository repo, MigXmlParser parser, Validator validator,
                             InvestigationService investigations, JobRepository jobs) {
        this.service = service;
        this.repo = repo;
        this.parser = parser;
        this.validator = validator;
        this.investigations = investigations;
        this.jobs = jobs;
    }

    @PostMapping("/xml") @ResponseStatus(HttpStatus.CREATED)
    public InvoiceService.View xml(@RequestParam MultipartFile file, Principal p) throws IOException {
        InvoiceData d = parser.parse(file.getBytes());
        var errors = validator.validate(d);
        if (!errors.isEmpty()) throw new ConstraintViolationException(errors);
        return service.ingest(d, "XML", null, p.getName());
    }

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    public InvoiceService.View submit(@RequestBody @Valid Submit s, Principal p) {
        return service.ingest(s.invoice(), s.documentId() == null ? "MANUAL" : "IMAGE", s.documentId(), p.getName());
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) InvoiceRepository.Status status) { return repo.list(status); }

    @GetMapping("/{id}")
    public InvoiceService.View get(@PathVariable UUID id) { return service.view(id); }

    @GetMapping("/{id}/audit")
    public List<Map<String, Object>> audit(@PathVariable UUID id) { return repo.auditTrail(id); }

    @PostMapping("/{id}/rematch")
    public InvoiceService.View rematch(@PathVariable UUID id, Principal p) { return service.rematch(id, p.getName()); }

    @PostMapping("/{id}/aliases")
    public InvoiceService.View alias(@PathVariable UUID id, @RequestBody @Valid Alias a, Principal p) {
        return service.confirmAlias(id, a.lineSeq(), a.sku(), p.getName());
    }

    @PostMapping("/{id}/unit-conversions")
    public InvoiceService.View unit(@PathVariable UUID id, @RequestBody @Valid UnitFactor u, Principal p) {
        return service.confirmUnit(id, u.lineSeq(), u.factor(), p.getName());
    }

    @PostMapping("/{id}/credit-notes") @ResponseStatus(HttpStatus.CREATED)
    public InvoiceService.View credit(@PathVariable UUID id, @RequestBody @Valid CreditNote c, Principal p) {
        return service.addCreditNote(id, c, p.getName());
    }

    @PostMapping("/{id}/investigate") @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> investigate(@PathVariable UUID id, Principal p) {
        service.view(id);
        return Map.of("jobId", jobs.enqueue(Job.Type.INVESTIGATE, id, p.getName()));
    }

    @GetMapping("/{id}/investigation")
    public ResponseEntity<Map<String, Object>> investigation(@PathVariable UUID id) {
        return investigations.latest(id).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/{id}/investigation/{investigationId}/feedback") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void feedback(@PathVariable UUID id, @PathVariable long investigationId, @RequestBody @Valid Feedback f, Principal p) {
        investigations.feedback(id, investigationId, f.helpful(), f.comment(), p.getName());
    }

    @PostMapping("/{id}/approve")
    public InvoiceService.View approve(@PathVariable UUID id, @RequestBody @Valid Approve a, Principal p) {
        return service.approve(id, a.version(), a.reason(), p.getName());
    }

    @PostMapping("/{id}/reject")
    public InvoiceService.View reject(@PathVariable UUID id, @RequestBody @Valid Reject r, Principal p) {
        return service.reject(id, r.version(), r.reason(), p.getName());
    }

    @PostMapping("/{id}/payment-request")
    public Map<String, Object> pay(@PathVariable UUID id, Principal p) { return service.requestPayment(id, p.getName()); }
}
