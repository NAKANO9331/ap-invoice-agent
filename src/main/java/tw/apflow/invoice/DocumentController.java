package tw.apflow.invoice;

import java.io.IOException;
import java.security.Principal;
import java.util.*;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tw.apflow.job.*;

@RestController
@RequestMapping("/api")
public class DocumentController {
    private final DocumentService documents;
    private final JobRepository jobs;

    public DocumentController(DocumentService documents, JobRepository jobs) {
        this.documents = documents;
        this.jobs = jobs;
    }

    @GetMapping("/me")
    public Map<String, Object> me(Authentication a) {
        return Map.of("name", a.getName(), "roles", a.getAuthorities().stream().map(x -> x.getAuthority()).filter(x -> x.startsWith("ROLE_")).map(x -> x.substring(5)).toList());
    }

    @PostMapping("/documents") @ResponseStatus(HttpStatus.ACCEPTED)
    public DocumentService.View upload(@RequestParam MultipartFile file, Principal p) throws IOException { return documents.store(file.getBytes(), p.getName()); }

    @GetMapping("/documents/{id}")
    public DocumentService.View document(@PathVariable UUID id) { return documents.view(id); }

    @PostMapping("/documents/{id}/extract") @ResponseStatus(HttpStatus.ACCEPTED)
    public DocumentService.View retry(@PathVariable UUID id, Principal p) { return documents.retry(id, p.getName()); }

    @GetMapping("/documents/{id}/content")
    public ResponseEntity<byte[]> content(@PathVariable UUID id) {
        var c = documents.content(id);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(c.mime())).cacheControl(CacheControl.noStore()).body(c.bytes());
    }

    @GetMapping("/jobs/{id}")
    public Job job(@PathVariable long id) { return jobs.find(id).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "找不到任務", Map.of())); }
}
