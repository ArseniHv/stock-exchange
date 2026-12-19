package io.github.arsenihv.stockexchange.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Kills the instance that serves the request, to show that the service survives losing one.
 *
 * <p>The JVM halts at once, as in a crash: no response, no shutdown hooks, no graceful shutdown.
 * The caller of {@code /chaos} gets a 502 from nginx. The halted instance then refuses connections,
 * nginx sends every following request to the surviving instances, and Docker's restart policy
 * brings it back. ({@code System.exit} from inside a request made Spring's graceful shutdown wait
 * 30 s for that same request, while the half-dead instance kept accepting connections it never
 * answered, so nginx couldn't fail over.)
 */
@RestController
public class ChaosController {

    @PostMapping("/chaos")
    public void chaos() {
        Runtime.getRuntime().halt(1);
    }
}
