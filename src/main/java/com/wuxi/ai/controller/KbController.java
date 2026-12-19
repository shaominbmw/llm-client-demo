package com.wuxi.ai.controller;

import com.wuxi.ai.repository.PgVectorStore;
import com.wuxi.ai.service.KbService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库管理接口（每个接口一个注解方法）：
 *
 * <pre>
 * GET    /api/kb/documents         列表
 * DELETE /api/kb/documents/{id}    删除
 * POST   /api/kb/import            上传 PDF（multipart/form-data，字段 file）
 * </pre>
 */
@RestController
@RequestMapping("/api/kb")
public class KbController {

    private final KbService kbService;

    public KbController(KbService kbService) {
        this.kbService = kbService;
    }

    @GetMapping("/documents")
    public Map<String, Object> list() throws Exception {
        List<PgVectorStore.DocumentInfo> docs = kbService.listDocuments();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documents", docs);
        out.put("count", docs.size());
        out.put("chunks", kbService.countChunks());
        return out;
    }

    @DeleteMapping("/documents/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) throws Exception {
        boolean ok = kbService.deleteDocument(id);
        if (!ok) {
            return ResponseEntity.status(404).body(Map.of("error", "文档不存在: " + id));
        }
        return ResponseEntity.ok(Map.of("ok", true, "id", id));
    }

    @PostMapping("/import")
    public Map<String, Object> importPdf(@RequestParam("file") MultipartFile file) throws Exception {
        if (file.isEmpty()) {
            throw new IllegalArgumentException("上传的文件为空");
        }
        String filename = file.getOriginalFilename();
        KbService.ImportResult r = kbService.importUpload(filename, file.getBytes());

        System.out.printf("[%s] 导入 %s → %d 页 / %d chunks / %.1fs%n",
                LocalTime.now().withNano(0), r.id(),
                r.pageCount(), r.chunks(), r.tookMs() / 1000.0);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("id", r.id());
        out.put("title", r.title());
        out.put("pageCount", r.pageCount());
        out.put("chunks", r.chunks());
        out.put("tookMs", r.tookMs());
        return out;
    }
}
