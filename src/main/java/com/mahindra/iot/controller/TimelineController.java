package com.mahindra.iot.controller;

import com.mahindra.iot.service.TimelineService;
import com.mahindra.iot.service.TimelineService.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/timeline")
public class TimelineController {

    private final TimelineService timelineService;

    public TimelineController(TimelineService timelineService) {
        this.timelineService = timelineService;
    }

    @GetMapping
    public ResponseEntity<MachineTimeline> getTimeline(
            @RequestParam String machineId,
            @RequestParam(defaultValue = "24") int hours) {
        if (machineId == null || machineId.isBlank()) {
            // A client mistake, so 400 (a plain IllegalArgumentException would surface as 500).
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "machineId is required");
        }
        // Out-of-range windows fall back to the default instead of failing.
        if (hours < 1 || hours > 72) {
            hours = 24;
        }
        return ResponseEntity.ok(
            timelineService.buildTimeline(machineId, hours));
    }
}
