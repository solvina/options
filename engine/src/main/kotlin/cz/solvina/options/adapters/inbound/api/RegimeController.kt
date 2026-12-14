package cz.solvina.options.adapters.inbound.api

import cz.solvina.options.domain.features.regime.RegimeWarmupService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * Trend-regime freshness and a manual re-initialisation trigger.
 *   GET  /regime/status            → fresh/stale counts, stale symbols, last pass
 *   POST /regime/refresh?all=false → refresh stale symbols (all=true: every symbol), in the background
 */
@RestController
@RequestMapping("/regime")
class RegimeController(
    private val warmupService: RegimeWarmupService,
) {
    @GetMapping("/status")
    fun status(): RegimeWarmupService.Status = warmupService.status()

    @PostMapping("/refresh")
    fun refresh(
        @RequestParam(defaultValue = "false") all: Boolean,
    ): ResponseEntity<Map<String, Any>> =
        if (warmupService.requestRefresh(all)) {
            ResponseEntity.status(HttpStatus.ACCEPTED).body(mapOf("started" to true, "all" to all))
        } else {
            ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("started" to false, "reason" to "a refresh is already running"))
        }
}
