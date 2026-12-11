package com.potg.remote;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Exposes remote browser readiness and detected browser binary status. */
@RestController
public class RemoteController {

    private final RemoteBrowserManager manager;

    public RemoteController(RemoteBrowserManager manager) {
        this.manager = manager;
    }

    @GetMapping("/api/remote/status")
    public RemoteBrowserManager.BrowserStatus status() {
        return manager.status();
    }
}
