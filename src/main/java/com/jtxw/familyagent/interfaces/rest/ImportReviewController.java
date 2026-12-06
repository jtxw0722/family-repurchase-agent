package com.jtxw.familyagent.interfaces.rest;

import com.jtxw.familyagent.application.ImportReviewService;
import org.springframework.web.bind.annotation.*;

/**
 * @Author: jtxw
 * @Date: 2026/12/06 12:06:19
 * @Description: 提供导入审核列表查询和批量处理接口
 */
@RestController
@RequestMapping("/api/tools/import-review")
public class ImportReviewController {
    private final ImportReviewService service;

    public ImportReviewController(ImportReviewService service) {
        this.service = service;
    }

    @GetMapping
    public ImportReviewService.Queue queue(@RequestParam(defaultValue = "false") boolean includeResolved) {
        return service.queue(includeResolved);
    }

    @PostMapping
    public ImportReviewService.Result apply(@RequestBody ImportReviewService.Command command) {
        return service.apply(command);
    }
}
