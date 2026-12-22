package com.windsoft.shipyard.controller;

import com.windsoft.shipyard.service.PythonDependencyRepository;
import com.windsoft.shipyard.service.WheelhouseIndex;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

/** pip Simple HTML 协议，独立于控制台会话且只提供 Wheel。 */
@RestController
@RequestMapping("/wheelhouse")
public class WheelhouseController {
    private final PythonDependencyRepository repository;
    private final WheelhouseIndex index;

    public WheelhouseController(PythonDependencyRepository repository, WheelhouseIndex index) {
        this.repository = repository;
        this.index = index;
    }

    private boolean authorize(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        int status = repository.pipStatus(request.getHeader("Authorization"));
        if (status == 200) return true;
        if (status == 404) {
            response.setStatus(status);
            return false;
        }
        response.setHeader("WWW-Authenticate", "Basic realm=\"Shipyard Wheelhouse\"");
        response.setStatus(401);
        return false;
    }

    @GetMapping({"/simple", "/resolve/simple", "/simple/{name}", "/resolve/simple/{name}"})
    public void page(@PathVariable(required = false) String name, HttpServletRequest request,
                     HttpServletResponse response) throws IOException {
        if (!authorize(request, response)) return;
        String project = name == null ? null : WheelhouseIndex.project(name);
        if (name != null && project == null) { response.setStatus(404); return; }
        String uri = request.getRequestURI();
        if (!uri.endsWith("/") || (name != null && !name.equals(project))) {
            response.setStatus(301);
            response.setHeader("Location", (uri.endsWith("/") ? "../" : "") + (name == null ? "simple" : project) + "/");
            return;
        }
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null) { response.setStatus(503); return; }
            String links = name == null ? index.projects() : index.links(project, lease.autoPull,
                    uri.endsWith("/resolve/simple/" + project + "/"));
            if (name != null && links.isEmpty()) { response.setStatus(404); return; }
            response.setContentType("text/html;charset=UTF-8");
            response.getWriter().write("<!DOCTYPE html><html><head><title>Shipyard Wheelhouse</title></head><body>\n"
                    + links + "</body></html>");
        } catch (IllegalArgumentException | IOException error) {
            if (response.isCommitted()) throw error;
            response.setStatus(502);
        }
    }

    @GetMapping({"/simple/{name}/{sha}/{file}", "/resolve/simple/{name}/{sha}/{file}"})
    public void download(@PathVariable String name, @PathVariable String sha, @PathVariable String file,
                         HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!authorize(request, response)) return;
        if (!name.equals(WheelhouseIndex.project(name))) { response.setStatus(404); return; }
        try (PythonDependencyRepository.Lease lease = repository.acquire()) {
            if (lease == null) { response.setStatus(503); return; }
            Path wheel = index.wheel(name, sha, file, lease.autoPull);
            if (wheel == null) { response.setStatus(404); return; }
            response.setContentType("application/octet-stream");
            response.setContentLengthLong(Files.size(wheel));
            if (!"HEAD".equals(request.getMethod())) Files.copy(wheel, response.getOutputStream());
        } catch (IllegalArgumentException | IOException error) {
            if (response.isCommitted()) throw error;
            response.resetBuffer();
            response.setHeader("Content-Length", "0");
            response.setStatus(502);
        }
    }
}
