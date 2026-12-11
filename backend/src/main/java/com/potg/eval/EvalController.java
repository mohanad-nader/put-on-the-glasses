package com.potg.eval;

import java.io.IOException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves axe-core to the page that is being evaluated (sim/50-evaluate.js adds a script tag for
 * it when the tester asks for an evaluation). The file is not in git history by default: put it
 * in src/main/resources/eval/axe.min.js with scripts/vendor-axe.cjs. Without it the answer is a
 * 404, the script tag fails, and the tester shows a message that says what to do.
 */
@RestController
public class EvalController {

    static final String AXE_RESOURCE = "eval/axe.min.js";

    private static final MediaType JAVASCRIPT = new MediaType("text", "javascript", java.nio.charset.StandardCharsets.UTF_8);

    private final Resource axe;

    public EvalController() {
        this(new ClassPathResource(AXE_RESOURCE));
    }

    // for tests
    EvalController(Resource axe) {
        this.axe = axe;
    }

    @GetMapping("/api/eval/axe.js")
    public ResponseEntity<byte[]> axe() throws IOException {
        if (!axe.exists()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.TEXT_PLAIN)
                    .cacheControl(CacheControl.noStore())
                    .body("axe-core is not installed on the tester server. Run backend/scripts/vendor-axe.cjs."
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return ResponseEntity.ok()
                .contentType(JAVASCRIPT)
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.maxAge(java.time.Duration.ofHours(1)).cachePublic())
                .body(axe.getInputStream().readAllBytes());
    }
}
