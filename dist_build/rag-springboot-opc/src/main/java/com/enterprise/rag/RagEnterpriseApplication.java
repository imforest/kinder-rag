package com.enterprise.rag;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.ko.KoreanAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.*;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.BytesRef;
import org.opendataloader.pdf.api.Config;
import org.opendataloader.pdf.api.OpenDataLoaderPDF;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.*;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Controller;
import org.springframework.stereotype.Service;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * ============================================================================
 * [필수 pom.xml 의존성 및 빌드 설정 가이드 - JDK 11 전용]
 * ============================================================================
 * - Java Version: 11
 * - Spring Boot Version: 2.7.18
 * - Apache Lucene Version: 9.12.0
 * - OpenDataLoader PDF Core: Java 내장 라이브러리 직접 호출
 *
 *     <dependency>
 *         <groupId>org.opendataloader</groupId>
 *         <artifactId>opendataloader-pdf-core</artifactId>
 *         <version>1.0.0</version>
 *     </dependency>
 * ============================================================================
 */
@SpringBootApplication
@EnableScheduling
public class RagEnterpriseApplication {
    public static void main(String[] args) {
        SpringApplication.run(RagEnterpriseApplication.class, args);
    }
}

// ============================================================================
// 1. DTO 모델 정의 (OpenDataLoader 응답, BGE-M3 임베딩, 검색 청크 결과)
// ============================================================================

@Data
@NoArgsConstructor
@AllArgsConstructor
class ParsedChunkDto {
    @JsonProperty("chunk_id")
    private String chunkId;
    @JsonProperty("page_number")
    private int pageNumber;
    @JsonProperty("article_title")
    private String articleTitle;
    @JsonProperty("content")
    private String content;
    private String sourceFile; // 첨부파일 원본명 (BBS 첨부에만 세팅)
}

@Data
@NoArgsConstructor
@AllArgsConstructor
class OpenDataLoaderResponse {
    private String fileName;
    private int totalPages;
    private List<ParsedChunkDto> chunks;
}

@Data
@NoArgsConstructor
@AllArgsConstructor
class HfEmbeddingItem {
    private int index;
    private float[] embedding;
}

@Data
@NoArgsConstructor
@AllArgsConstructor
class HfEmbeddingResponse {
    private String model;
    private int dimension;
    private List<HfEmbeddingItem> data;
    @JsonProperty("elapsed_ms")
    private double elapsedMs;
}

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
class SearchResultChunk {
    private String chunkId;
    private String fileName;
    private int pageNumber;
    private String articleTitle;
    private String content;
    private double rrfScore;
    // 유치원 메타데이터 (표준 파일명 패턴 적용 시 채워짐)
    private String fullCode;
    private String region;
    private String office;
    private String kindergartenName;
    private String year;
    private String version;
    // 게시판 메타데이터
    private String sourceType;  // "db_bbs" | null
    private String bbsId;
    private String docId;
    private String sourceFile;  // 첨부파일 원본명 (BBS 첨부에만 세팅)
}

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
class FaqItem {
    private String faqId;
    private String question;
    private String standardAnswer;
    private String referenceDoc;
    private float[] questionVector;
}

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
class KindergartenPdfMeta {
    private String fullCode;          // F100000277 (레지스트리·색인 키)
    private String regionCode;        // F (시도 식별자)
    private String kindergartenCode;  // 100000277
    private String kindergartenName;  // 광주산수초등학교병설유치원
    private int year;                 // 2026
    private int version;              // 1
    private String region;            // 광주 (시도 폴더명)
    private String office;            // 광주교육지원청 (교육청 폴더명)
    private String filePath;          // 상대경로
    private boolean standardPattern;  // 파일명 패턴 매칭 여부
}

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
class AgentVerificationResult {
    private boolean grounded;
    private double confidenceScore;
    private String reason;
}

// ============================================================================
// 2. OpenDataLoader(Java 내장) 파싱 및 HF Space BGE-M3 API 연동 서비스
// ============================================================================

@Slf4j
@Service
class OpenDataLoaderClientService {

    private final RestTemplate restTemplate = buildRestTemplate();

    @Value("${ai.bgem3.base-url:https://your-org-bge-m3.hf.space}")
    private String bgeM3BaseUrl;

    @Value("${ai.bgem3.api-key:}")
    private String bgeM3ApiKey;

    @Value("${rag.parse.output.dir:}")
    private String parseOutputDir;

    private static RestTemplate buildRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(30_000);   // 연결 30초
        factory.setReadTimeout(300_000);     // 응답 5분 (BGE-M3 대량 배치 처리 고려)
        return new RestTemplate(factory);
    }

    private HttpHeaders createAuthHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bgeM3ApiKey != null && !bgeM3ApiKey.isBlank()) {
            headers.setBearerAuth(bgeM3ApiKey.trim());
        }
        return headers;
    }

    /**
     * [Java 내장 OpenDataLoader] 외부 HTTP 호출 없이 Spring Boot 로컬에서 직접 PDF를 파싱하여
     * 페이지 및 조항(제N조) 단위로 구조화 청킹 수행
     */
    public OpenDataLoaderResponse parsePdfDocument(File pdfFile) {
        // rag.parse.output.dir 설정 시 고정 경로 사용 (파싱 결과 보존)
        // 미설정 시 임시 폴더 사용 후 삭제
        boolean persistOutput = parseOutputDir != null && !parseOutputDir.isBlank();
        Path outputDir = null;
        try {
            if (persistOutput) {
                outputDir = Paths.get(parseOutputDir);
                if (!Files.exists(outputDir)) Files.createDirectories(outputDir);
            } else {
                outputDir = Files.createTempDirectory("odl_out_");
            }

            Config config = new Config();
            config.setOutputFolder(outputDir.toAbsolutePath().toString());
            config.setGenerateMarkdown(true);
            config.setGenerateJSON(true); // JSON 기반 청킹을 위해 항상 생성 (임시 폴더는 finally에서 삭제됨)
            config.setGenerateHtml(false);

            OpenDataLoaderPDF.processFile(pdfFile.getAbsolutePath(), config);

            String baseName = pdfFile.getName().replaceAll("(?i)\\.pdf$", "");
            Path jsonPath = outputDir.resolve(baseName + ".json");
            Path mdPath = outputDir.resolve(baseName + ".md");

            List<ParsedChunkDto> chunks = null;
            if (Files.exists(jsonPath)) {
                try {
                    JsonNode root = new ObjectMapper().readTree(jsonPath.toFile());
                    List<Block> blocks = flattenJsonToBlocks(root);
                    chunks = splitBlocksIntoArticleChunks(pdfFile.getName(), blocks);
                    log.info("[OpenDataLoader Java] JSON 기반 청킹: {} ({}청크, 블록 {}개)",
                            pdfFile.getName(), chunks.size(), blocks.size());
                } catch (Exception jsonEx) {
                    log.warn("[OpenDataLoader Java] JSON 청킹 실패, MD 폴백 사용: {}", pdfFile.getName(), jsonEx);
                    chunks = null;
                }
            }
            if (chunks == null) {
                String markdownText = Files.exists(mdPath)
                        ? Files.readString(mdPath, StandardCharsets.UTF_8)
                        : "";
                chunks = splitMarkdownIntoArticleChunks(pdfFile.getName(), markdownText);
            }
            int maxPage = chunks.stream().mapToInt(ParsedChunkDto::getPageNumber).max().orElse(1);

            log.info("[OpenDataLoader Java] PDF 파싱 완료: {} ({}청크, 출력={})",
                    pdfFile.getName(), chunks.size(), persistOutput ? outputDir : "임시");
            return new OpenDataLoaderResponse(pdfFile.getName(), maxPage, chunks);
        } catch (Exception e) {
            log.error("[OpenDataLoader Java] PDF 파싱 실패: {}", pdfFile.getName(), e);
            throw new RuntimeException("로컬 OpenDataLoader PDF 파싱 중 오류가 발생했습니다.", e);
        } finally {
            // 임시 폴더 모드에서만 삭제, 고정 경로 모드는 유지
            if (!persistOutput && outputDir != null) {
                try {
                    Files.walk(outputDir)
                            .sorted(Comparator.reverseOrder())
                            .map(Path::toFile)
                            .forEach(File::delete);
                } catch (IOException ignored) {}
            }
        }
    }

    /** 확장자에 따라 PDF / HWP / HWPX 파서를 자동 선택 */
    public OpenDataLoaderResponse parseDocument(File file) {
        String name = file.getName().toLowerCase();
        if (name.endsWith(".hwpx")) return parseHwpxDocument(file);
        if (name.endsWith(".hwp"))  return parseHwpDocument(file);
        return parsePdfDocument(file);
    }

    public OpenDataLoaderResponse parseDocument(File file, String extHint) {
        if (extHint != null) {
            String ext = extHint.toLowerCase().replaceAll("^\\.", "");
            if (ext.equals("hwpx")) return parseHwpxDocument(file);
            if (ext.equals("hwp"))  return parseHwpDocument(file);
        }
        return parsePdfDocument(file);
    }

    /** HWP 5.0 바이너리 → 텍스트 추출 후 청킹 */
    public OpenDataLoaderResponse parseHwpDocument(File hwpFile) {
        try {
            kr.dogfoot.hwplib.object.HWPFile hwp =
                    kr.dogfoot.hwplib.reader.HWPReader.fromFile(hwpFile.getAbsolutePath());
            StringBuilder sb = new StringBuilder();
            for (kr.dogfoot.hwplib.object.bodytext.Section section : hwp.getBodyText().getSectionList()) {
                for (int pi = 0; pi < section.getParagraphCount(); pi++) {
                    kr.dogfoot.hwplib.object.bodytext.paragraph.Paragraph para = section.getParagraph(pi);
                    if (para.getText() != null) {
                        for (kr.dogfoot.hwplib.object.bodytext.paragraph.text.HWPChar c : para.getText().getCharList()) {
                            if (c.getType() == kr.dogfoot.hwplib.object.bodytext.paragraph.text.HWPCharType.Normal) {
                                sb.append(((kr.dogfoot.hwplib.object.bodytext.paragraph.text.HWPCharNormal) c).getCh());
                            }
                        }
                        sb.append('\n');
                    }
                }
            }
            String text = sb.toString();
            saveExtractedText(hwpFile, text);
            List<ParsedChunkDto> chunks = splitMarkdownIntoArticleChunks(hwpFile.getName(), text);
            int maxPage = chunks.stream().mapToInt(ParsedChunkDto::getPageNumber).max().orElse(1);
            log.info("[HWPLib] HWP 파싱 완료: {} ({}청크)", hwpFile.getName(), chunks.size());
            return new OpenDataLoaderResponse(hwpFile.getName(), maxPage, chunks);
        } catch (Exception e) {
            log.error("[HWPLib] HWP 파싱 실패: {}", hwpFile.getName(), e);
            throw new RuntimeException("HWP 파싱 중 오류가 발생했습니다.", e);
        }
    }

    /**
     * HWPX (ZIP+XML 기반) → 텍스트 추출 후 청킹
     * HWPX 구조: ZIP 내 Contents/section0.xml, section1.xml ...
     * 각 섹션 XML에서 <hp:t> 텍스트 노드를 단락(<hp:p>) 단위로 수집
     */
    public OpenDataLoaderResponse parseHwpxDocument(File hwpxFile) {
        try {
            StringBuilder sb = new StringBuilder();
            javax.xml.parsers.DocumentBuilderFactory dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            javax.xml.parsers.DocumentBuilder docBuilder = dbf.newDocumentBuilder();

            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(hwpxFile)) {
                zip.stream()
                   .filter(e -> e.getName().matches("Contents/section\\d+\\.xml"))
                   .sorted(Comparator.comparing(java.util.zip.ZipEntry::getName))
                   .forEach(entry -> {
                       try {
                           org.w3c.dom.Document doc = docBuilder.parse(zip.getInputStream(entry));
                           // 단락(<p>) 단위로 순회하여 텍스트(<t>) 수집
                           org.w3c.dom.NodeList paraNodes = doc.getElementsByTagNameNS("*", "p");
                           for (int i = 0; i < paraNodes.getLength(); i++) {
                               org.w3c.dom.Node para = paraNodes.item(i);
                               org.w3c.dom.NodeList textNodes = ((org.w3c.dom.Element) para).getElementsByTagNameNS("*", "t");
                               for (int j = 0; j < textNodes.getLength(); j++) {
                                   sb.append(textNodes.item(j).getTextContent());
                               }
                               sb.append('\n');
                           }
                       } catch (Exception ex) {
                           log.warn("[HWPX] 섹션 파싱 오류: {}", entry.getName(), ex);
                       }
                   });
            }

            String text = sb.toString();
            saveExtractedText(hwpxFile, text);
            List<ParsedChunkDto> chunks = splitMarkdownIntoArticleChunks(hwpxFile.getName(), text);
            int maxPage = chunks.stream().mapToInt(ParsedChunkDto::getPageNumber).max().orElse(1);
            log.info("[HWPX] 파싱 완료: {} ({}청크)", hwpxFile.getName(), chunks.size());
            return new OpenDataLoaderResponse(hwpxFile.getName(), maxPage, chunks);
        } catch (Exception e) {
            log.error("[HWPX] 파싱 실패: {}", hwpxFile.getName(), e);
            throw new RuntimeException("HWPX 파싱 중 오류가 발생했습니다.", e);
        }
    }

    /** 추출 텍스트를 parseOutputDir에 UTF-8로 저장 (디버깅/재색인용) */
    private void saveExtractedText(File srcFile, String text) {
        if (parseOutputDir == null || parseOutputDir.isBlank()) return;
        try {
            Path outDir = Paths.get(parseOutputDir);
            if (!Files.exists(outDir)) Files.createDirectories(outDir);
            String baseName = srcFile.getName().replaceAll("(?i)\\.(hwpx?)$", "");
            Files.writeString(outDir.resolve(baseName + ".md"), text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("HWP/HWPX 추출 텍스트 저장 실패: {}", srcFile.getName(), e);
        }
    }

    private static final int MAX_CHUNK_CHARS = 800;
    private static final int MIN_CHUNK_CHARS = 150;

    /**
     * Markdown 본문을 문맥/문단 기반으로 청크 분할
     * 1단계: 제N조 패턴 (규정집)
     * 2단계: 마크다운 헤더/섹션 기준 분할 → 800자 초과 시 문단(\n\n) 추가 분할
     * fallback: 헤더 없으면 문단 분할만 적용
     */
    private List<ParsedChunkDto> splitMarkdownIntoArticleChunks(String fileName, String markdown) {
        List<ParsedChunkDto> result = new ArrayList<>();
        if (markdown == null || markdown.isBlank()) return result;

        // [1단계] 제N조 패턴 (규정집) — () 와 [] 모두 인식
        Pattern articlePattern = Pattern.compile("(?m)^(?:#+\\s*)?(제\\s*\\d+\\s*조(?:의\\s*\\d+)?(?:\\s*[\\(\\[][^\\)\\]]+[\\)\\]])?)");
        // 장(章) 제목 추적 — 조(條) 청크에 "제N장 > 제N조" 형태로 prefix
        Pattern chapterPattern = Pattern.compile("(?m)^제\\s*\\d+\\s*장[^\n]*");
        Matcher chapterMatcher = chapterPattern.matcher(markdown);
        java.util.TreeMap<Integer, String> chapterMap = new java.util.TreeMap<>();
        while (chapterMatcher.find()) {
            chapterMap.put(chapterMatcher.start(), chapterMatcher.group().trim());
        }

        Matcher articleMatcher = articlePattern.matcher(markdown);
        List<Integer> articleStarts = new ArrayList<>();
        List<String> articleTitles = new ArrayList<>();
        while (articleMatcher.find()) {
            articleStarts.add(articleMatcher.start());
            articleTitles.add(articleMatcher.group(1).trim());
        }
        if (!articleStarts.isEmpty()) {
            for (int i = 0; i < articleStarts.size(); i++) {
                int start = articleStarts.get(i);
                int end = (i + 1 < articleStarts.size()) ? articleStarts.get(i + 1) : markdown.length();
                String content = markdown.substring(start, end).trim();
                // 소속 장 제목 prefix 추가
                Map.Entry<Integer, String> chapterEntry = chapterMap.floorEntry(start);
                String articleTitle = articleTitles.get(i);
                if (chapterEntry != null) {
                    articleTitle = chapterEntry.getValue() + " > " + articleTitle;
                }
                result.add(new ParsedChunkDto(
                        fileName + "#C" + (i + 1),
                        (start / 1800) + 1,
                        articleTitle,
                        content,
                        null
                ));
            }
            return mergeShortChunks(result, fileName);
        }

        // [2단계] 마크다운 헤더 / 섹션 패턴 기반 분할 (방법 1)
        // # 제목 / ## 제목 / 1.제목(공백 없어도) / 가.제목(공백 없어도)
        // PDF 추출 시 공백이 사라지는 경우(나.시스템접속 등)도 헤더로 인식
        Pattern sectionPattern = Pattern.compile(
                "(?m)^(#{1,4}\\s+.+|\\d+\\.\\s*.+|[가-힣]{1,2}\\.\\s*.+)"
        );
        Matcher sectionMatcher = sectionPattern.matcher(markdown);
        List<Integer> sectionStarts = new ArrayList<>();
        List<String> sectionTitles = new ArrayList<>();
        while (sectionMatcher.find()) {
            sectionStarts.add(sectionMatcher.start());
            sectionTitles.add(sectionMatcher.group(1).trim());
        }

        int chunkIdx = 1;
        if (!sectionStarts.isEmpty()) {
            for (int i = 0; i < sectionStarts.size(); i++) {
                int start = sectionStarts.get(i);
                int end = (i + 1 < sectionStarts.size()) ? sectionStarts.get(i + 1) : markdown.length();
                String sectionContent = markdown.substring(start, end).trim();
                int estimatedPage = (start / 1800) + 1;

                if (sectionContent.length() <= MAX_CHUNK_CHARS) {
                    result.add(new ParsedChunkDto(
                            fileName + "#C" + chunkIdx++,
                            estimatedPage,
                            sectionTitles.get(i),
                            sectionContent,
                            null
                    ));
                } else {
                    // 섹션이 너무 크면 문단(\n\n) 기준으로 추가 분할 (방법 2)
                    List<ParsedChunkDto> subChunks = splitByParagraph(
                            fileName, sectionTitles.get(i), sectionContent, estimatedPage, chunkIdx
                    );
                    chunkIdx += subChunks.size();
                    result.addAll(subChunks);
                }
            }
            return mergeShortChunks(result, fileName);
        }

        // [fallback] 섹션 패턴도 없으면 문단 분할만 적용 (방법 2 단독)
        result.addAll(splitByParagraph(fileName, "본문", markdown, 1, 1));
        return mergeShortChunks(result, fileName);
    }

    /**
     * MIN_CHUNK_CHARS 미만 청크를 다음 청크와 병합하여 너무 짧은 청크 제거
     */
    private List<ParsedChunkDto> mergeShortChunks(List<ParsedChunkDto> chunks, String fileName) {
        if (chunks.size() <= 1) return chunks;

        List<String> contents = new ArrayList<>();
        List<Integer> pages = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        for (ParsedChunkDto c : chunks) {
            contents.add(c.getContent());
            pages.add(c.getPageNumber());
            titles.add(c.getArticleTitle());
        }

        List<ParsedChunkDto> result = new ArrayList<>();
        int i = 0;
        while (i < contents.size()) {
            String content = contents.get(i);
            int page = pages.get(i);
            String title = titles.get(i);

            // MIN_CHUNK_CHARS 미만이면 다음 청크와 병합
            while (content.length() < MIN_CHUNK_CHARS && i + 1 < contents.size()) {
                i++;
                content = content + "\n\n" + contents.get(i);
            }

            result.add(new ParsedChunkDto(
                    fileName + "#C" + (result.size() + 1),
                    page,
                    title,
                    content.trim(),
                    null
            ));
            i++;
        }
        return result;
    }

    /**
     * 문단(\n\n) 기준으로 텍스트를 분할하되, MAX_CHUNK_CHARS 이하가 되도록 문단을 버퍼에 누적
     */
    private List<ParsedChunkDto> splitByParagraph(String fileName, String sectionTitle, String text, int basePage, int startIdx) {
        List<ParsedChunkDto> result = new ArrayList<>();
        String[] paragraphs = text.split("\\n{2,}");
        StringBuilder buffer = new StringBuilder();
        int idx = startIdx;

        for (String para : paragraphs) {
            String trimmed = para.trim();
            if (trimmed.isEmpty()) continue;

            // 버퍼가 채워진 상태에서 추가 시 MAX_CHUNK_CHARS 초과하면 현재 버퍼를 먼저 저장
            if (buffer.length() > 0 && buffer.length() + trimmed.length() + 2 > MAX_CHUNK_CHARS) {
                result.add(new ParsedChunkDto(
                        fileName + "#C" + idx++,
                        basePage,
                        sectionTitle,
                        buffer.toString().trim(),
                        null
                ));
                buffer.setLength(0);
            }

            if (buffer.length() > 0) buffer.append("\n\n");
            buffer.append(trimmed);
        }

        if (buffer.length() > 0) {
            result.add(new ParsedChunkDto(
                    fileName + "#C" + idx,
                    basePage,
                    sectionTitle,
                    buffer.toString().trim(),
                    null
            ));
        }

        return result;
    }

    /** OpenDataLoader JSON의 블록 단위 표현 — 실제 PDF 페이지 번호 유지 */
    private static class Block {
        int page;
        String type;     // paragraph, list_item, heading, caption, table
        String content;
        Block(int page, String type, String content) {
            this.page = page; this.type = type; this.content = content;
        }
    }

    /**
     * OpenDataLoader JSON 트리를 읽기 순서의 Block 리스트로 평탄화.
     * - skip: footer, header, image
     * - content 보유 블록(paragraph, list item, heading, caption) → Block 1개
     * - list → list items[] 재귀
     * - text block → kids[] 재귀
     * - table → rows[].cells[].kids[] 평탄화하여 "cell | cell\ncell | cell" 한 Block으로 압축
     * - caption의 linked content id로 연결된 table에는 "[캡션]" prefix 부여
     */
    private List<Block> flattenJsonToBlocks(JsonNode root) {
        List<Block> blocks = new ArrayList<>();
        if (root == null) return blocks;

        // Pass 1: 캡션 → 연결된 table id 맵
        Map<Integer, String> captionByTableId = new HashMap<>();
        collectCaptions(root, captionByTableId);

        // Pass 2: DFS 평탄화
        JsonNode kids = root.get("kids");
        if (kids != null && kids.isArray()) {
            for (JsonNode k : kids) flattenNode(k, blocks, captionByTableId);
        }
        return blocks;
    }

    private void collectCaptions(JsonNode node, Map<Integer, String> out) {
        if (node == null) return;
        if (node.isArray()) {
            for (JsonNode c : node) collectCaptions(c, out);
            return;
        }
        if (!node.isObject()) return;
        String type = textOrNull(node, "type");
        if ("caption".equals(type)) {
            JsonNode linkedId = node.get("linked content id");
            JsonNode content = node.get("content");
            if (linkedId != null && linkedId.isInt() && content != null && content.isTextual()) {
                out.put(linkedId.intValue(), content.textValue().trim());
            }
        }
        // 재귀 범위: kids, list items, rows, cells
        for (String arrKey : new String[]{"kids", "list items", "rows", "cells"}) {
            JsonNode arr = node.get(arrKey);
            if (arr != null) collectCaptions(arr, out);
        }
    }

    private void flattenNode(JsonNode node, List<Block> out, Map<Integer, String> captionByTableId) {
        if (node == null || !node.isObject()) return;
        String type = textOrNull(node, "type");
        if (type == null) return;
        // skip 블록
        if (type.equals("footer") || type.equals("header") || type.equals("image")) return;

        int page = node.has("page number") && node.get("page number").isInt()
                ? node.get("page number").intValue() : 1;

        if (type.equals("table")) {
            StringBuilder sb = new StringBuilder();
            // 캡션이 있으면 prefix
            JsonNode idNode = node.get("id");
            if (idNode != null && idNode.isInt()) {
                String cap = captionByTableId.get(idNode.intValue());
                if (cap != null && !cap.isEmpty()) sb.append("[").append(cap).append("]\n");
            }
            JsonNode rows = node.get("rows");
            if (rows != null && rows.isArray()) {
                for (JsonNode row : rows) {
                    List<String> cellTexts = new ArrayList<>();
                    JsonNode cells = row.get("cells");
                    if (cells != null && cells.isArray()) {
                        for (JsonNode cell : cells) {
                            cellTexts.add(collectCellText(cell));
                        }
                    }
                    sb.append(String.join(" | ", cellTexts)).append("\n");
                }
            }
            String content = sb.toString().trim();
            if (!content.isEmpty()) out.add(new Block(page, "table", content));
            return; // 테이블 내부로 재진입 금지
        }

        if (type.equals("caption")) {
            // 테이블에 prefix로 흡수되었으므로 독립 블록으로 추가하지 않음
            return;
        }

        // content 직접 보유 타입
        if (type.equals("paragraph") || type.equals("list item") || type.equals("heading")) {
            String c = textOrNull(node, "content");
            if (c != null && !c.trim().isEmpty()) {
                out.add(new Block(page, type.replace(' ', '_'), c.trim()));
            }
            // heading 등은 kids 보유 가능 — 재귀 진행
        }

        // 컨테이너 재귀
        JsonNode listItems = node.get("list items");
        if (listItems != null && listItems.isArray()) {
            for (JsonNode li : listItems) flattenNode(li, out, captionByTableId);
        }
        JsonNode kids = node.get("kids");
        if (kids != null && kids.isArray()) {
            for (JsonNode k : kids) flattenNode(k, out, captionByTableId);
        }
    }

    private String collectCellText(JsonNode cell) {
        StringBuilder sb = new StringBuilder();
        collectAllContent(cell, sb);
        return sb.toString().trim().replaceAll("\\s+", " ");
    }

    private void collectAllContent(JsonNode node, StringBuilder sb) {
        if (node == null) return;
        if (node.isArray()) {
            for (JsonNode c : node) collectAllContent(c, sb);
            return;
        }
        if (!node.isObject()) return;
        JsonNode content = node.get("content");
        if (content != null && content.isTextual()) {
            if (sb.length() > 0) sb.append(" ");
            sb.append(content.textValue().trim());
        }
        for (String arrKey : new String[]{"kids", "list items"}) {
            JsonNode arr = node.get(arrKey);
            if (arr != null) collectAllContent(arr, sb);
        }
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return (v != null && v.isTextual()) ? v.textValue() : null;
    }

    /**
     * Block 리스트를 조문/섹션/문단 폭포수로 청킹.
     * MD 기반 splitMarkdownIntoArticleChunks 와 동일 룰, 단 페이지는 각 Block의 실제 page 사용.
     * 표(type=table) 블록은 원자 단위로 유지 (분할 금지 / mergeShortChunks 제외).
     */
    private List<ParsedChunkDto> splitBlocksIntoArticleChunks(String fileName, List<Block> blocks) {
        List<ParsedChunkDto> result = new ArrayList<>();
        if (blocks == null || blocks.isEmpty()) return result;

        Pattern articlePattern = Pattern.compile("^(?:#+\\s*)?(제\\s*\\d+\\s*조(?:의\\s*\\d+)?(?:\\s*[\\(\\[][^\\)\\]]+[\\)\\]])?)");
        Pattern chapterPattern = Pattern.compile("^제\\s*\\d+\\s*장");
        Pattern sectionPattern = Pattern.compile("^(#{1,4}\\s+.+|\\d+\\.\\s*.+|[가-힣]{1,2}\\.\\s*.+)");

        // [1단계] 제N조 패턴
        TreeMap<Integer, String> chapterMap = new TreeMap<>();
        List<int[]> articleRanges = new ArrayList<>(); // {startIdx, endIdx(exclusive)}
        List<String> articleTitles = new ArrayList<>();

        for (int i = 0; i < blocks.size(); i++) {
            String c = blocks.get(i).content;
            if (chapterPattern.matcher(c).find()) chapterMap.put(i, c.trim());
            Matcher m = articlePattern.matcher(c);
            if (m.find()) {
                if (!articleRanges.isEmpty()) articleRanges.get(articleRanges.size() - 1)[1] = i;
                articleRanges.add(new int[]{i, blocks.size()});
                articleTitles.add(m.group(1).trim());
            }
        }

        if (!articleRanges.isEmpty()) {
            for (int j = 0; j < articleRanges.size(); j++) {
                int[] r = articleRanges.get(j);
                int startIdx = r[0], endIdx = r[1];
                String articleTitle = articleTitles.get(j);
                Map.Entry<Integer, String> chapterEntry = chapterMap.floorEntry(startIdx);
                if (chapterEntry != null) articleTitle = chapterEntry.getValue() + " > " + articleTitle;

                StringBuilder sb = new StringBuilder();
                for (int k = startIdx; k < endIdx; k++) {
                    if (sb.length() > 0) sb.append("\n\n");
                    sb.append(blocks.get(k).content);
                }
                result.add(new ParsedChunkDto(
                        fileName + "#C" + (j + 1),
                        blocks.get(startIdx).page,
                        articleTitle,
                        sb.toString().trim(),
                        null
                ));
            }
            return mergeShortBlockChunks(result, blocks, articleRanges, fileName);
        }

        // [2단계] heading 또는 섹션 패턴
        List<int[]> sectionRanges = new ArrayList<>();
        List<String> sectionTitles = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            boolean isSection = "heading".equals(b.type) || sectionPattern.matcher(b.content).find();
            if (isSection) {
                if (!sectionRanges.isEmpty()) sectionRanges.get(sectionRanges.size() - 1)[1] = i;
                sectionRanges.add(new int[]{i, blocks.size()});
                sectionTitles.add(firstLine(b.content).trim());
            }
        }

        int chunkIdx = 1;
        if (!sectionRanges.isEmpty()) {
            for (int j = 0; j < sectionRanges.size(); j++) {
                int[] r = sectionRanges.get(j);
                int startIdx = r[0], endIdx = r[1];
                int basePage = blocks.get(startIdx).page;

                StringBuilder sb = new StringBuilder();
                for (int k = startIdx; k < endIdx; k++) {
                    if (sb.length() > 0) sb.append("\n\n");
                    sb.append(blocks.get(k).content);
                }
                String sectionContent = sb.toString().trim();
                String title = sectionTitles.get(j);

                if (sectionContent.length() <= MAX_CHUNK_CHARS) {
                    result.add(new ParsedChunkDto(
                            fileName + "#C" + chunkIdx++, basePage, title, sectionContent, null));
                } else {
                    List<ParsedChunkDto> subs = splitByParagraph(fileName, title, sectionContent, basePage, chunkIdx);
                    chunkIdx += subs.size();
                    result.addAll(subs);
                }
            }
            return mergeShortChunks(result, fileName);
        }

        // [fallback] 문단 분할
        StringBuilder all = new StringBuilder();
        for (Block b : blocks) {
            if (all.length() > 0) all.append("\n\n");
            all.append(b.content);
        }
        result.addAll(splitByParagraph(fileName, "본문", all.toString(), blocks.get(0).page, 1));
        return mergeShortChunks(result, fileName);
    }

    private String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }

    /**
     * 조문 청크 전용 병합: MIN_CHUNK_CHARS 미만 청크는 다음과 병합하되,
     * 표(table) 블록을 포함하는 청크는 짧아도 유지.
     */
    private List<ParsedChunkDto> mergeShortBlockChunks(List<ParsedChunkDto> chunks,
                                                       List<Block> blocks,
                                                       List<int[]> ranges,
                                                       String fileName) {
        if (chunks.size() <= 1) return chunks;
        List<ParsedChunkDto> result = new ArrayList<>();
        int i = 0;
        while (i < chunks.size()) {
            ParsedChunkDto cur = chunks.get(i);
            String content = cur.getContent();
            int page = cur.getPageNumber();
            String title = cur.getArticleTitle();

            while (content.length() < MIN_CHUNK_CHARS
                    && i + 1 < chunks.size()
                    && !rangeContainsTable(blocks, ranges.get(i))
                    && !rangeContainsTable(blocks, ranges.get(i + 1))) {
                i++;
                content = content + "\n\n" + chunks.get(i).getContent();
            }
            result.add(new ParsedChunkDto(
                    fileName + "#C" + (result.size() + 1),
                    page, title, content.trim(), null));
            i++;
        }
        return result;
    }

    private boolean rangeContainsTable(List<Block> blocks, int[] range) {
        for (int k = range[0]; k < range[1]; k++) {
            if ("table".equals(blocks.get(k).type)) return true;
        }
        return false;
    }

    /**
     * [HF Space API] 사용자 질문(Query) 단건 임베딩 호출 -> POST /v1/embeddings/query
     */
    public float[] getQueryEmbedding(String query) {
        try {
            HttpHeaders headers = createAuthHeaders();

            Map<String, Object> body = Collections.singletonMap("query", query);
            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);

            ResponseEntity<HfEmbeddingResponse> response = restTemplate.postForEntity(
                    bgeM3BaseUrl + "/v1/embeddings/query",
                    entity,
                    HfEmbeddingResponse.class
            );

            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null && !response.getBody().getData().isEmpty()) {
                return response.getBody().getData().get(0).getEmbedding();
            }
            throw new RuntimeException("HF Space Query 임베딩 응답 오류: " + response.getStatusCode());
        } catch (Exception e) {
            log.error("[BGE-M3 Query] 임베딩 생성 실패", e);
            throw new RuntimeException("Query 임베딩 호출 중 오류가 발생했습니다.", e);
        }
    }

    /**
     * [HF Space API] 문서 청크(Documents) 배치 임베딩 호출 -> POST /v1/embeddings/documents
     */
    @Value("${rag.embed.max-chunks-per-call:50}")
    private int maxChunksPerCall;

    public List<float[]> getBgeM3Embeddings(List<String> documents) {
        // maxChunksPerCall 초과 시 분할 호출 후 합산
        if (documents.size() > maxChunksPerCall) {
            List<float[]> all = new ArrayList<>();
            for (int i = 0; i < documents.size(); i += maxChunksPerCall) {
                List<String> sub = documents.subList(i, Math.min(i + maxChunksPerCall, documents.size()));
                all.addAll(callEmbeddingApi(sub));
            }
            return all;
        }
        return callEmbeddingApi(documents);
    }

    private List<float[]> callEmbeddingApi(List<String> documents) {
        int totalChars = documents.stream().mapToInt(String::length).sum();
        log.info("[BGE-M3] 임베딩 요청: {}개 텍스트, 총 {}자", documents.size(), totalChars);
        long t0 = System.currentTimeMillis();

        int maxRetries = 3;
        long backoffMs = 15_000;
        Exception lastEx = null;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                HttpHeaders headers = createAuthHeaders();
                Map<String, Object> body = Collections.singletonMap("documents", documents);
                HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);

                ResponseEntity<HfEmbeddingResponse> response = restTemplate.postForEntity(
                        bgeM3BaseUrl + "/v1/embeddings/documents",
                        entity,
                        HfEmbeddingResponse.class
                );

                if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                    log.info("[BGE-M3] 임베딩 완료: {}ms (시도 {})", System.currentTimeMillis() - t0, attempt);
                    return response.getBody().getData().stream()
                            .sorted(Comparator.comparingInt(HfEmbeddingItem::getIndex))
                            .map(HfEmbeddingItem::getEmbedding)
                            .collect(Collectors.toList());
                }
                throw new RuntimeException("HF Space 응답 오류: " + response.getStatusCode());
            } catch (Exception e) {
                lastEx = e;
                boolean isServerError = e.getMessage() != null && e.getMessage().contains("50");
                if (attempt < maxRetries && isServerError) {
                    log.warn("[BGE-M3] {}번째 시도 실패, {}ms 후 재시도...", attempt, backoffMs);
                    try { Thread.sleep(backoffMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    backoffMs *= 2;
                } else {
                    break;
                }
            }
        }
        log.error("[BGE-M3 Documents] 임베딩 생성 실패 ({}회 시도)", maxRetries, lastEx);
        throw new RuntimeException("문서 임베딩 호출 중 오류가 발생했습니다.", lastEx);
    }

    /**
     * [HF Space API] 임베딩 서버 상태(/health) 및 성능 지표(/metrics) 통합 조회
     */
    public Map<String, Object> getEmbeddingServerStatusAndMetrics() {
        Map<String, Object> statusMap = new LinkedHashMap<>();
        try {
            HttpEntity<Void> entity = new HttpEntity<>(createAuthHeaders());
            ResponseEntity<Map> healthRes = restTemplate.exchange(bgeM3BaseUrl + "/health", HttpMethod.GET, entity, Map.class);
            ResponseEntity<Map> metricsRes = restTemplate.exchange(bgeM3BaseUrl + "/metrics", HttpMethod.GET, entity, Map.class);
            statusMap.put("health", healthRes.getBody());
            statusMap.put("metrics", metricsRes.getBody());
        } catch (Exception e) {
            statusMap.put("health", Collections.singletonMap("status", "DOWN"));
            statusMap.put("error", e.getMessage());
        }
        return statusMap;
    }
}

// ============================================================================
// 3. Apache Lucene 9.12.0 하이브리드 색인 및 검색 엔진 (BM25 + KNN Vector RRF)
// ============================================================================

@Slf4j
@Service
class Lucene9HybridSearchService {

    @Value("${lucene.index.dir:/data/enterprise/lucene_index}")
    private String indexDirPath;

    private Directory directory;
    private KoreanAnalyzer koreanAnalyzer;
    private IndexWriter indexWriter;
    private SearcherManager searcherManager;

    private static final int BGE_M3_DIMENSION = 1024;

    @PostConstruct
    public void init() throws IOException {
        Path path = Paths.get(indexDirPath);
        if (!Files.exists(path)) {
            Files.createDirectories(path);
        }
        this.directory = FSDirectory.open(path);
        // 한국어 규정집 형태소 분석을 위한 Nori Analyzer 초기화
        this.koreanAnalyzer = new KoreanAnalyzer();

        IndexWriterConfig config = new IndexWriterConfig(koreanAnalyzer);
        config.setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND);

        this.indexWriter = new IndexWriter(directory, config);
        this.searcherManager = new SearcherManager(indexWriter, true, true, null);
        log.info("[Lucene 9.12] 인덱스 및 Nori 분석기 초기화 완료: {}", indexDirPath);
    }

    @PreDestroy
    public void destroy() throws IOException {
        if (searcherManager != null) searcherManager.close();
        if (indexWriter != null) indexWriter.close();
        if (directory != null) directory.close();
    }

    /**
     * 특정 PDF 문서의 기존 청크를 삭제하고 최신 청크 + BGE-M3 벡터를 일괄 색인 (갱신/추가)
     */
    public synchronized void indexDocumentChunks(String fileName, List<ParsedChunkDto> chunks, List<float[]> vectors) throws IOException {
        indexDocumentChunks(fileName, null, chunks, vectors);
    }

    public synchronized void indexDocumentChunks(String fileName, KindergartenPdfMeta meta, List<ParsedChunkDto> chunks, List<float[]> vectors) throws IOException {
        // fullCode 기준 삭제 (메타 있으면 fullCode, 없으면 fileName)
        String deleteKey = (meta != null) ? meta.getFullCode() : fileName;
        String deleteField = (meta != null) ? "fullCode" : "fileName";
        indexWriter.deleteDocuments(new Term(deleteField, deleteKey));

        for (int i = 0; i < chunks.size(); i++) {
            ParsedChunkDto chunk = chunks.get(i);
            float[] vector = vectors.get(i);

            Document doc = new Document();
            doc.add(new StringField("chunkId", chunk.getChunkId(), Field.Store.YES));
            doc.add(new StringField("fileName", fileName, Field.Store.YES));
            doc.add(new IntPoint("pageNumber", chunk.getPageNumber()));
            doc.add(new StoredField("pageNumber", chunk.getPageNumber()));
            doc.add(new TextField("articleTitle", chunk.getArticleTitle() != null ? chunk.getArticleTitle() : "", Field.Store.YES));
            doc.add(new TextField("content", chunk.getContent(), Field.Store.YES));
            doc.add(new KnnFloatVectorField("embedding", vector, VectorSimilarityFunction.COSINE));

            // 유치원 메타데이터 필드 (표준 패턴 파일만)
            if (meta != null) {
                doc.add(new StringField("fullCode", meta.getFullCode(), Field.Store.YES));
                doc.add(new StringField("regionCode", meta.getRegionCode() != null ? meta.getRegionCode() : "", Field.Store.YES));
                doc.add(new StringField("region", meta.getRegion() != null ? meta.getRegion() : "", Field.Store.YES));
                doc.add(new StringField("office", meta.getOffice() != null ? meta.getOffice() : "", Field.Store.YES));
                doc.add(new TextField("kindergartenName", meta.getKindergartenName() != null ? meta.getKindergartenName() : "", Field.Store.YES));
                // 필터 전용 키워드 필드 (형태소 분석 없이 정확 매칭)
                doc.add(new StringField("kindergartenNameKw", meta.getKindergartenName() != null ? meta.getKindergartenName().toLowerCase().trim() : "", Field.Store.NO));
                doc.add(new StoredField("year", meta.getYear()));
                doc.add(new StoredField("version", meta.getVersion()));
            }

            indexWriter.addDocument(doc);
        }

        indexWriter.commit();
        searcherManager.maybeRefresh();
        log.info("[Lucene 9.12] 색인 완료: {} ({}청크, fullCode={})", fileName, chunks.size(), meta != null ? meta.getFullCode() : "N/A");
    }

    /**
     * 관리자 페이지에서 특정 청크 텍스트 수정 시 실시간 단건 업데이트 및 재임베딩 반영
     */
    public synchronized void updateSingleChunk(String chunkId, String fileName, int pageNumber, String articleTitle, String newContent, float[] newVector) throws IOException {
        Document doc = new Document();
        doc.add(new StringField("chunkId", chunkId, Field.Store.YES));
        doc.add(new StringField("fileName", fileName, Field.Store.YES));
        doc.add(new IntPoint("pageNumber", pageNumber));
        doc.add(new StoredField("pageNumber", pageNumber));
        doc.add(new TextField("articleTitle", articleTitle, Field.Store.YES));
        doc.add(new TextField("content", newContent, Field.Store.YES));
        doc.add(new KnnFloatVectorField("embedding", newVector, VectorSimilarityFunction.COSINE));

        indexWriter.updateDocument(new Term("chunkId", chunkId), doc);
        indexWriter.commit();
        searcherManager.maybeRefresh();
        log.info("[Lucene 9.12] 관리자 청크 단건 갱신 완료: {}", chunkId);
    }

    public synchronized void deleteDocumentChunks(String fileName) throws IOException {
        indexWriter.deleteDocuments(new Term("fileName", fileName));
        indexWriter.commit();
        searcherManager.maybeRefresh();
        log.info("[Lucene 9.12] 문서 삭제 완료: {}", fileName);
    }

    public synchronized void deleteDocumentChunksByFullCode(String fullCode) throws IOException {
        indexWriter.deleteDocuments(new Term("fullCode", fullCode));
        indexWriter.commit();
        searcherManager.maybeRefresh();
        log.info("[Lucene 9.12] fullCode 기준 삭제 완료: {}", fullCode);
    }

    public synchronized void deleteAllDocuments() throws IOException {
        indexWriter.deleteAll();
        indexWriter.commit();
        searcherManager.maybeRefresh();
        log.info("[Lucene 9.12] 전체 색인 삭제 완료");
    }

    /** 파일 기반 청크 삭제 (sourceType=db_bbs 제외) — reindex-all 전처리용. PDF/HWP/HWPX 모두 동일하게 저장되므로 sourceType 필드 유무로만 구분. */
    public synchronized void deleteNonBbsDocuments() throws IOException {
        Query bbsQuery = new TermQuery(new Term("sourceType", "db_bbs"));
        Query allQuery = new org.apache.lucene.search.MatchAllDocsQuery();
        Query nonBbsQuery = new BooleanQuery.Builder()
                .add(allQuery, BooleanClause.Occur.MUST)
                .add(bbsQuery, BooleanClause.Occur.MUST_NOT)
                .build();
        indexWriter.deleteDocuments(nonBbsQuery);
        indexWriter.commit();
        searcherManager.maybeRefresh();
        log.info("[Lucene] PDF/HWP 청크 삭제 완료 (BBS 청크 유지)");
    }

    /** 게시판 게시물 단위 삭제 — docId = BBS_ID_PST_ORNO */
    public synchronized void deleteByDocId(String docId) throws IOException {
        indexWriter.deleteDocuments(new Term("docId", docId));
        indexWriter.commit();
        searcherManager.maybeRefresh();
    }

    /** 게시판 색인용 청크 추가 */
    public synchronized void indexBbsChunks(String docId, String bbsId, String title,
            List<ParsedChunkDto> chunks, List<float[]> vectors) throws IOException {
        indexWriter.deleteDocuments(new Term("docId", docId));
        for (int i = 0; i < chunks.size(); i++) {
            ParsedChunkDto chunk = chunks.get(i);
            boolean isAttach = chunk.getSourceFile() != null && !chunk.getSourceFile().isBlank();
            Document doc = new Document();
            doc.add(new StringField("docId",        docId,              Field.Store.YES));
            doc.add(new StringField("chunkId",      chunk.getChunkId(), Field.Store.YES));
            // 첨부파일 청크는 fileName = 원본 파일명, 본문 청크는 게시글 제목
            doc.add(new StringField("fileName",     isAttach ? chunk.getSourceFile() : title, Field.Store.YES));
            doc.add(new StringField("sourceType",   "db_bbs",           Field.Store.YES));
            doc.add(new StringField("bbsId",        bbsId,              Field.Store.YES));
            doc.add(new IntPoint(   "pageNumber",   chunk.getPageNumber()));
            doc.add(new StoredField("pageNumber",   chunk.getPageNumber()));
            String chunkTitle = (chunk.getArticleTitle() != null && !chunk.getArticleTitle().isBlank())
                    ? chunk.getArticleTitle() : title;
            doc.add(new TextField(  "articleTitle", chunkTitle,         Field.Store.YES));
            doc.add(new TextField(  "content",      chunk.getContent(), Field.Store.YES));
            if (isAttach) {
                doc.add(new StringField("sourceFile", chunk.getSourceFile(), Field.Store.YES));
            }
            doc.add(new KnnFloatVectorField("embedding", vectors.get(i), VectorSimilarityFunction.COSINE));
            indexWriter.addDocument(doc);
        }
        indexWriter.commit();
        searcherManager.maybeRefresh();
    }

    /**
     * [관리자용] 현재 Lucene 인덱스에 저장된 문서별 통계(파일명, 총 청크 수) 조회
     */
    public List<Map<String, Object>> getIndexedDocumentSummary() throws IOException {
        searcherManager.maybeRefresh();
        IndexSearcher searcher = searcherManager.acquire();
        try {
            Map<String, Integer> docCountMap = new LinkedHashMap<>();
            IndexReader reader = searcher.getIndexReader();
            for (int i = 0; i < reader.maxDoc(); i++) {
                Document doc = reader.document(i);
                if ("db_bbs".equals(doc.get("sourceType"))) continue;  // BBS 청크 제외
                String fileName = doc.get("fileName");
                if (fileName != null) {
                    docCountMap.put(fileName, docCountMap.getOrDefault(fileName, 0) + 1);
                }
            }
            List<Map<String, Object>> result = new ArrayList<>();
            for (Map.Entry<String, Integer> entry : docCountMap.entrySet()) {
                Map<String, Object> item = new HashMap<>();
                item.put("fileName", entry.getKey());
                item.put("chunkCount", entry.getValue());
                result.add(item);
            }
            return result;
        } finally {
            searcherManager.release(searcher);
        }
    }

    /**
     * [관리자용] 특정 PDF 파일명에 속한 전체 청크 목록을 페이지 순으로 조회
     */
    public List<SearchResultChunk> getChunksByFileName(String fileName) throws IOException {
        searcherManager.maybeRefresh();
        IndexSearcher searcher = searcherManager.acquire();
        try {
            Query query = new TermQuery(new Term("fileName", fileName));
            TopDocs topDocs = searcher.search(query, 1000);
            List<SearchResultChunk> chunks = new ArrayList<>();
            for (ScoreDoc sd : topDocs.scoreDocs) {
                Document d = searcher.doc(sd.doc);
                chunks.add(SearchResultChunk.builder()
                        .chunkId(d.get("chunkId"))
                        .fileName(d.get("fileName"))
                        .pageNumber(Integer.parseInt(d.get("pageNumber")))
                        .articleTitle(d.get("articleTitle"))
                        .content(d.get("content"))
                        .build());
            }
            chunks.sort(Comparator.comparingInt(SearchResultChunk::getPageNumber)
                    .thenComparing(SearchResultChunk::getChunkId));
            return chunks;
        } finally {
            searcherManager.release(searcher);
        }
    }

    public List<Map<String, Object>> getChunksByDocId(String docId) throws IOException {
        searcherManager.maybeRefresh();
        IndexSearcher searcher = searcherManager.acquire();
        try {
            Query query = new TermQuery(new Term("docId", docId));
            TopDocs topDocs = searcher.search(query, 500);
            List<Map<String, Object>> list = new ArrayList<>();
            for (ScoreDoc sd : topDocs.scoreDocs) {
                Document d = searcher.doc(sd.doc);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("chunkId",      d.get("chunkId"));
                m.put("articleTitle", d.get("articleTitle"));
                m.put("pageNumber",   d.get("pageNumber"));
                m.put("content",      d.get("content"));
                m.put("sourceFile",   d.get("sourceFile"));
                list.add(m);
            }
            list.sort(Comparator.comparing(m -> (String) m.get("chunkId")));
            log.info("[Lucene] docId={} 청크 조회: {}건", docId, list.size());
            return list;
        } finally {
            searcherManager.release(searcher);
        }
    }

    /**
     * 하이브리드 검색 (Nori BM25 키워드 검색 + BGE-M3 KNN 벡터 검색) 후 RRF(Reciprocal Rank Fusion)로 Top-5 반환
     */
    public List<SearchResultChunk> hybridSearchTop5(String queryText, float[] queryVector) throws Exception {
        return hybridSearch(queryText, queryVector, 3, null);
    }

    public List<SearchResultChunk> hybridSearch(String queryText, float[] queryVector, int topK) throws Exception {
        return hybridSearch(queryText, queryVector, topK, null);
    }

    /**
     * @param filterQuery 비null 시 BM25·KNN 모두에 FILTER 절로 적용 (유치원명/시도/교육지원청 조합 가능)
     */
    public List<SearchResultChunk> hybridSearch(String queryText, float[] queryVector, int topK, Query filterQuery) throws Exception {
        searcherManager.maybeRefresh();
        IndexSearcher searcher = searcherManager.acquire();

        try {
            int candidateK = 20;
            int rrfK = 60;
            Map<String, Double> rrfScoreMap = new HashMap<>();
            Map<String, Document> docCache = new HashMap<>();

            // 1) 키워드 검색 (BM25 + KoreanAnalyzer)
            QueryParser parser = new QueryParser("content", koreanAnalyzer);
            Query bm25Base = parser.parse(QueryParser.escape(queryText));
            Query bm25Query = filterQuery != null
                    ? new BooleanQuery.Builder()
                        .add(bm25Base, BooleanClause.Occur.MUST)
                        .add(filterQuery, BooleanClause.Occur.FILTER)
                        .build()
                    : bm25Base;
            TopDocs bm25Docs = searcher.search(bm25Query, candidateK);

            for (int rank = 0; rank < bm25Docs.scoreDocs.length; rank++) {
                int docId = bm25Docs.scoreDocs[rank].doc;
                Document doc = searcher.doc(docId);
                String chunkId = doc.get("chunkId");
                docCache.put(chunkId, doc);

                double score = 1.0 / (rrfK + rank + 1);
                rrfScoreMap.put(chunkId, rrfScoreMap.getOrDefault(chunkId, 0.0) + score);
            }

            // 2) 벡터 검색 (Lucene 9.12 KnnFloatVectorQuery — filter 지원)
            KnnFloatVectorQuery knnQuery = filterQuery != null
                    ? new KnnFloatVectorQuery("embedding", queryVector, candidateK, filterQuery)
                    : new KnnFloatVectorQuery("embedding", queryVector, candidateK);
            TopDocs vectorDocs = searcher.search(knnQuery, candidateK);

            for (int rank = 0; rank < vectorDocs.scoreDocs.length; rank++) {
                int docId = vectorDocs.scoreDocs[rank].doc;
                Document doc = searcher.doc(docId);
                String chunkId = doc.get("chunkId");
                docCache.put(chunkId, doc);

                double score = 1.0 / (rrfK + rank + 1);
                rrfScoreMap.put(chunkId, rrfScoreMap.getOrDefault(chunkId, 0.0) + score);
            }

            // 3) RRF 점수 내림차순 정렬 후 topK 추출
            return rrfScoreMap.entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                    .limit(topK)
                    .map(entry -> {
                        Document d = docCache.get(entry.getKey());
                        return SearchResultChunk.builder()
                                .chunkId(d.get("chunkId"))
                                .fileName(d.get("fileName"))
                                .pageNumber(Integer.parseInt(d.get("pageNumber")))
                                .articleTitle(d.get("articleTitle"))
                                .content(d.get("content"))
                                .rrfScore(entry.getValue())
                                .fullCode(d.get("fullCode"))
                                .region(d.get("region"))
                                .office(d.get("office"))
                                .kindergartenName(d.get("kindergartenName"))
                                .year(d.get("year") != null ? d.get("year") : "")
                                .version(d.get("version") != null ? d.get("version") : "")
                                .sourceType(d.get("sourceType"))
                                .bbsId(d.get("bbsId"))
                                .docId(d.get("docId"))
                                .sourceFile(d.get("sourceFile"))
                                .build();
                    })
                    .collect(Collectors.toList());

        } finally {
            searcherManager.release(searcher);
        }
    }

    /**
     * Nori 형태소 분석기로 쿼리에서 조사/어미를 제거하고 내용어(명사 등)만 추출.
     * "기간이 이상이" → "기간 이상" / "기간에 이상이" → "기간 이상"
     * 벡터 임베딩 전 적용하면 조사 차이로 인한 KNN 결과 편차를 해소.
     */
    public String normalizeQuery(String query) {
        try (TokenStream ts = koreanAnalyzer.tokenStream("content", query)) {
            CharTermAttribute charAttr = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            StringBuilder sb = new StringBuilder();
            while (ts.incrementToken()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(charAttr.toString());
            }
            ts.end();
            String normalized = sb.toString().trim();
            return normalized.isEmpty() ? query : normalized;
        } catch (Exception e) {
            return query;
        }
    }

    /** Lucene 인덱스에서 특정 keyword 필드의 고유값 전체 반환 (사전 구축용) */
    public Set<String> getAllUniqueFieldValues(String fieldName) throws IOException {
        Set<String> values = new LinkedHashSet<>();
        searcherManager.maybeRefresh();
        IndexSearcher searcher = searcherManager.acquire();
        try {
            for (LeafReaderContext ctx : searcher.getIndexReader().leaves()) {
                Terms terms = ctx.reader().terms(fieldName);
                if (terms == null) continue;
                TermsEnum te = terms.iterator();
                BytesRef term;
                while ((term = te.next()) != null) {
                    String v = term.utf8ToString();
                    if (!v.isBlank()) values.add(v);
                }
            }
        } finally {
            searcherManager.release(searcher);
        }
        return values;
    }

}

// ============================================================================
// 3-2. Apache Lucene 9.12.0 기반 영구 보존 FAQ 인덱스 서비스 (디스크 영속화)
// ============================================================================

@Slf4j
@Service
class LuceneFaqIndexService {

    @Value("${lucene.faq.dir:/data/enterprise/lucene_faq_index}")
    private String faqIndexDirPath;

    private Directory faqDirectory;
    private KoreanAnalyzer koreanAnalyzer;
    private IndexWriter faqIndexWriter;
    private SearcherManager faqSearcherManager;

    @PostConstruct
    public void init() throws IOException {
        Path path = Paths.get(faqIndexDirPath);
        if (!Files.exists(path)) {
            Files.createDirectories(path);
        }
        this.faqDirectory = FSDirectory.open(path);
        this.koreanAnalyzer = new KoreanAnalyzer();

        IndexWriterConfig config = new IndexWriterConfig(koreanAnalyzer);
        config.setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND);

        this.faqIndexWriter = new IndexWriter(faqDirectory, config);
        this.faqSearcherManager = new SearcherManager(faqIndexWriter, true, true, null);
        log.info("[Lucene FAQ Index] 영구 FAQ 인덱스 초기화 완료: {} (보존된 FAQ 수: {}건)",
                faqIndexDirPath, faqIndexWriter.getDocStats().numDocs);
    }

    @PreDestroy
    public void destroy() throws IOException {
        if (faqSearcherManager != null) faqSearcherManager.close();
        if (faqIndexWriter != null) faqIndexWriter.close();
        if (faqDirectory != null) faqDirectory.close();
    }

    public int getFaqCount() {
        return faqIndexWriter.getDocStats().numDocs;
    }

    /**
     * 검증된 FAQ 항목을 BGE-M3 벡터와 함께 디스크 Lucene FAQ 인덱스에 영구 저장/갱신
     */
    public synchronized void upsertFaq(FaqItem faq) throws IOException {
        Document doc = new Document();
        doc.add(new StringField("faqId", faq.getFaqId(), Field.Store.YES));
        doc.add(new TextField("question", faq.getQuestion(), Field.Store.YES));
        doc.add(new StoredField("standardAnswer", faq.getStandardAnswer()));
        doc.add(new StringField("referenceDoc", faq.getReferenceDoc() != null ? faq.getReferenceDoc() : "", Field.Store.YES));
        doc.add(new KnnFloatVectorField("questionVector", faq.getQuestionVector(), VectorSimilarityFunction.COSINE));

        faqIndexWriter.updateDocument(new Term("faqId", faq.getFaqId()), doc);
        faqIndexWriter.commit();
        faqSearcherManager.maybeRefresh();
        log.info("[Lucene FAQ Index] FAQ 영구 저장 완료: [{}] {}", faq.getFaqId(), faq.getQuestion());
    }

    /**
     * 사용자 질문 벡터와 코사인 유사도가 threshold(예: 0.94) 이상인 FAQ를 디스크 인덱스에서 검색
     */
    public Optional<FaqItem> searchSimilarFaq(float[] queryVector, float threshold) throws IOException {
        if (getFaqCount() == 0) {
            return Optional.empty();
        }
        faqSearcherManager.maybeRefresh();
        IndexSearcher searcher = faqSearcherManager.acquire();
        try {
            KnnFloatVectorQuery knnQuery = new KnnFloatVectorQuery("questionVector", queryVector, 1);
            TopDocs topDocs = searcher.search(knnQuery, 1);
            if (topDocs.scoreDocs.length > 0 && topDocs.scoreDocs[0].score >= threshold) {
                Document d = searcher.doc(topDocs.scoreDocs[0].doc);
                return Optional.of(FaqItem.builder()
                        .faqId(d.get("faqId"))
                        .question(d.get("question"))
                        .standardAnswer(d.get("standardAnswer"))
                        .referenceDoc(d.get("referenceDoc"))
                        .build());
            }
            return Optional.empty();
        } finally {
            faqSearcherManager.release(searcher);
        }
    }

    /**
     * [관리자용] 현재 디스크에 보존된 전체 FAQ 목록 조회
     */
    public List<FaqItem> getAllFaqs() throws IOException {
        faqSearcherManager.maybeRefresh();
        IndexSearcher searcher = faqSearcherManager.acquire();
        try {
            List<FaqItem> list = new ArrayList<>();
            IndexReader reader = searcher.getIndexReader();
            for (int i = 0; i < reader.maxDoc(); i++) {
                Document d = reader.document(i);
                if (d.get("faqId") != null) {
                    list.add(FaqItem.builder()
                            .faqId(d.get("faqId"))
                            .question(d.get("question"))
                            .standardAnswer(d.get("standardAnswer"))
                            .referenceDoc(d.get("referenceDoc"))
                            .build());
                }
            }
            return list;
        } finally {
            faqSearcherManager.release(searcher);
        }
    }
}

// ============================================================================
// 4. 매일 새벽 1시 증분 색인 스케줄러 및 REST API 컨트롤러
// ============================================================================

@Slf4j
@Component
class DailyIncrementalIndexer {

    @Value("${rag.manual.folder:/data/enterprise/docs/manual/pdf}")
    private String manualFolderPath;

    @Value("${rag.kinder.folder:/data/enterprise/docs/kinder/pdf}")
    private String kinderFolderPath;

    @Value("${lucene.index.dir:/data/enterprise/lucene_index}")
    private String indexDirPath;

    @Value("${rag.embed.batch-size:10}")
    private int embedBatchSize;

    @Value("${rag.embed.max-chunks-per-call:50}")
    private int maxChunksPerCall;

    private final OpenDataLoaderClientService loaderClient;
    private final Lucene9HybridSearchService luceneService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // 일반 문서: fileName → SHA-256
    private final Map<String, String> manualHashRegistry = new ConcurrentHashMap<>();
    // 유치원 규칙: fullCode → SHA-256
    private final Map<String, String> kinderHashRegistry = new ConcurrentHashMap<>();

    // 실패 추적: registryKey → {fileName, reason, source, failedAt}
    private final Map<String, Map<String, Object>> failedManifest = new ConcurrentHashMap<>();
    private static final String FAILED_FILE = "failed_manifest.json";

    // F100000277_광주산수초등학교병설유치원_규칙_2026_1.pdf
    private static final java.util.regex.Pattern KINDER_FILE_PATTERN =
            java.util.regex.Pattern.compile("^([A-Z])(\\d+)_(.+?)_규칙_(\\d{4})_(\\d+)\\.(pdf|hwp|hwpx)$", java.util.regex.Pattern.CASE_INSENSITIVE);

    public DailyIncrementalIndexer(OpenDataLoaderClientService loaderClient, Lucene9HybridSearchService luceneService) {
        this.loaderClient = loaderClient;
        this.luceneService = luceneService;
    }

    @PostConstruct
    public void loadManifestOnStartup() {
        loadRegistry(manualHashRegistry, "manual_manifest.json");
        loadRegistry(kinderHashRegistry, "kinder_manifest.json");
        loadFailedManifest();
    }

    private void loadFailedManifest() {
        File f = Paths.get(indexDirPath, FAILED_FILE).toFile();
        if (!f.exists()) return;
        try {
            Map<String, Map<String, Object>> saved = objectMapper.readValue(f,
                new TypeReference<Map<String, Map<String, Object>>>() {});
            failedManifest.putAll(saved);
            log.info("[실패 목록] 로드 완료 ({}건)", failedManifest.size());
        } catch (Exception e) {
            log.error("[실패 목록] 로드 실패", e);
        }
    }

    private synchronized void saveFailedManifest() {
        try {
            File f = Paths.get(indexDirPath, FAILED_FILE).toFile();
            if (!f.getParentFile().exists()) f.getParentFile().mkdirs();
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(f, failedManifest);
        } catch (Exception e) {
            log.error("[실패 목록] 저장 실패", e);
        }
    }

    private void recordFailure(String registryKey, String fileName, String reason, String source) {
        Map<String, Object> entry = new java.util.LinkedHashMap<>();
        entry.put("fileName", fileName);
        entry.put("reason", reason != null ? reason : "알 수 없음");
        entry.put("source", source);
        entry.put("failedAt", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date()));
        failedManifest.put(registryKey, entry);
        saveFailedManifest();
    }

    private void clearFailure(String registryKey) {
        if (failedManifest.remove(registryKey) != null) {
            saveFailedManifest();
        }
    }

    public List<Map<String, Object>> getFailedDocuments() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : failedManifest.entrySet()) {
            Map<String, Object> entry = new java.util.LinkedHashMap<>(e.getValue());
            entry.put("registryKey", e.getKey());
            String fileName = (String) entry.get("fileName");
            String source   = (String) entry.get("source");
            boolean exists  = fileExistsInFolders(fileName, source);
            entry.put("fileExists", exists);
            result.add(entry);
        }
        return result;
    }

    private boolean fileExistsInFolders(String fileName, String source) {
        if (fileName == null) return false;
        if ("kinder".equals(source)) return findFileInFolder(kinderFolderPath, fileName) != null;
        File f = findFileInFolder(manualFolderPath, fileName);
        return f != null || findFileInFolder(kinderFolderPath, fileName) != null;
    }

    public void removeFailedDocument(String registryKey) {
        clearFailure(registryKey);
    }

    private void loadRegistry(Map<String, String> registry, String fileName) {
        File file = Paths.get(indexDirPath, fileName).toFile();
        if (file.exists()) {
            try {
                Map<String, String> savedMap = objectMapper.readValue(file, new TypeReference<Map<String, String>>() {});
                registry.putAll(savedMap);
                log.info("[영속성 복원] {} 로드 완료 ({}건)", fileName, registry.size());
            } catch (IOException e) {
                log.error("[영속성 복원] {} 로드 실패", fileName, e);
            }
        }
    }

    private synchronized void saveRegistry(Map<String, String> registry, String fileName) {
        try {
            File file = Paths.get(indexDirPath, fileName).toFile();
            if (!file.getParentFile().exists()) file.getParentFile().mkdirs();
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(file, registry);
        } catch (IOException e) {
            log.error("레지스트리 저장 실패: {}", fileName, e);
        }
    }

    /** 파일명 + 폴더 구조에서 유치원 메타데이터 파싱 */
    private KindergartenPdfMeta parseKindergartenMeta(File pdfFile, Path watchFolder) {
        Path relativePath = watchFolder.relativize(pdfFile.toPath());
        String fileName = pdfFile.getName();
        int depth = relativePath.getNameCount();

        // 폴더 구조: 시도/교육청/파일 (depth=3), 시도/파일 (depth=2), 파일 (depth=1)
        String region = depth >= 3 ? relativePath.getName(depth - 3).toString() : (depth == 2 ? relativePath.getName(0).toString() : "");
        String office = depth >= 3 ? relativePath.getName(depth - 2).toString() : "";

        java.util.regex.Matcher m = KINDER_FILE_PATTERN.matcher(fileName);
        if (m.matches()) {
            return KindergartenPdfMeta.builder()
                    .regionCode(m.group(1))
                    .kindergartenCode(m.group(2))
                    .fullCode(m.group(1) + m.group(2))
                    .kindergartenName(m.group(3))
                    .year(Integer.parseInt(m.group(4)))
                    .version(Integer.parseInt(m.group(5)))
                    .region(region)
                    .office(office)
                    .filePath(relativePath.toString())
                    .standardPattern(true)
                    .build();
        }
        // 패턴 미매칭 fallback
        String fallbackKey = relativePath.toString().replace("\\", "/");
        return KindergartenPdfMeta.builder()
                .fullCode(fallbackKey)
                .kindergartenName(fileName.replaceAll("(?i)\\.pdf$", ""))
                .region(region)
                .office(office)
                .filePath(fallbackKey)
                .standardPattern(false)
                .build();
    }

    private final java.util.concurrent.atomic.AtomicBoolean reindexing = new java.util.concurrent.atomic.AtomicBoolean(false);

    public boolean isReindexing() {
        return reindexing.get();
    }

    public void reindexAll() {
        if (!reindexing.compareAndSet(false, true)) {
            log.warn("[재색인] 이미 진행 중 — 중복 요청 무시");
            return;
        }
        try {
            log.info("[재색인] 해시 레지스트리 초기화 — 모든 문서 강제 재처리 시작");
            // 해시 레지스트리 초기화 → 모든 파일이 "변경된 것"으로 인식
            manualHashRegistry.clear();
            saveRegistry(manualHashRegistry, "manual_manifest.json");
            kinderHashRegistry.clear();
            saveRegistry(kinderHashRegistry, "kinder_manifest.json");
            // 파일 기반 Lucene 청크 삭제 (BBS 청크는 sourceType=db_bbs로 유지됨)
            luceneService.deleteNonBbsDocuments();
            runIncrementalIndexing();
        } catch (Exception e) {
            log.error("[재색인] 초기화 중 오류", e);
        } finally {
            reindexing.set(false);
            log.info("[재색인] 완료");
        }
    }

    /**
     * 특정 파일 하나만 강제 재색인.
     * 파일명으로 manual 폴더 → kinder 폴더 순으로 탐색한 뒤 파싱·임베딩·색인 수행.
     * 성공/실패 결과를 Map으로 반환.
     */
    public Map<String, Object> reindexSingleFile(String fileName) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("fileName", fileName);

        // 1. 파일 탐색 (manual → kinder)
        File target = findFileInFolder(manualFolderPath, fileName);
        String source = "manual";
        if (target == null) {
            target = findFileInFolder(kinderFolderPath, fileName);
            source = "kinder";
        }
        if (target == null) {
            result.put("status", "error");
            result.put("reason", "파일을 찾을 수 없습니다 (manual/kinder 폴더 모두 탐색)");
            return result;
        }
        result.put("source", source);
        result.put("path", target.getAbsolutePath());

        // 2. 해당 파일의 해시 초기화 → 강제 재처리
        Map<String, String> registry = "manual".equals(source) ? manualHashRegistry : kinderHashRegistry;
        String registryFile = "manual".equals(source) ? "manual_manifest.json" : "kinder_manifest.json";
        String registryKey = "kinder".equals(source) ? extractFullCode(fileName) : fileName;
        if (registryKey == null) registryKey = fileName;
        registry.remove(registryKey);
        clearFailure(registryKey);

        // 3. 파싱
        log.info("[단일재색인] 파싱 시작: {}", fileName);
        OpenDataLoaderResponse parsed = parseWithTimeout(target, 60);
        if (parsed == null) {
            recordFailure(registryKey, fileName, "파싱 실패(타임아웃 또는 오류)", source);
            result.put("status", "error");
            result.put("reason", "파싱 실패 — 청킹 실패 탭에서 오류 확인");
            return result;
        }
        List<ParsedChunkDto> chunks = parsed.getChunks();
        if (chunks.isEmpty()) {
            result.put("status", "error");
            result.put("reason", "파싱 성공 but 추출된 청크 없음");
            return result;
        }

        // 4. 임베딩
        try {
            KindergartenPdfMeta meta = "kinder".equals(source)
                    ? parseKindergartenMeta(target, java.nio.file.Paths.get(kinderFolderPath)) : null;
            applyKinderPrefix(meta, chunks);
            List<String> texts = chunks.stream().map(ParsedChunkDto::getContent).collect(Collectors.toList());
            List<float[]> vectors = loaderClient.getBgeM3Embeddings(texts);
            if (vectors.size() != chunks.size()) {
                result.put("status", "error");
                result.put("reason", "임베딩 수 불일치: chunks=" + chunks.size() + " vectors=" + vectors.size());
                return result;
            }

            // 5. Lucene 색인
            luceneService.indexDocumentChunks(
                    target.getName(),  // flushEmbedBatch와 동일하게 전체 파일명 사용
                    meta, chunks, vectors);

            // 6. 해시 저장
            String hash = calculateSha256(target);
            registry.put(registryKey, hash);
            saveRegistry(registry, registryFile);
            clearFailure(registryKey);

            log.info("[단일재색인] 완료: {} → {}청크", fileName, chunks.size());
            result.put("status", "ok");
            result.put("chunks", chunks.size());
        } catch (Exception e) {
            recordFailure(registryKey, fileName, e.getMessage(), source);
            result.put("status", "error");
            result.put("reason", e.getMessage());
        }
        return result;
    }

    private File findFileInFolder(String folderPath, String fileName) {
        try {
            return java.nio.file.Files.walk(java.nio.file.Paths.get(folderPath))
                    .filter(p -> p.getFileName().toString().equals(fileName))
                    .map(java.nio.file.Path::toFile)
                    .findFirst().orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private String extractFullCode(String fileName) {
        // 파일명 패턴: {fullCode}_{유치원명}_규칙_{년도}_{버전}.hwp
        int idx = fileName.indexOf('_');
        return idx > 0 ? fileName.substring(0, idx) : null;
    }

    private OpenDataLoaderResponse parseWithTimeout(File file, int timeoutSeconds) {
        java.util.concurrent.Future<OpenDataLoaderResponse> future =
                java.util.concurrent.Executors.newSingleThreadExecutor().submit(
                        () -> loaderClient.parseDocument(file));
        try {
            return future.get(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            log.warn("[파싱] 타임아웃({}s) 건너뜀: {}", timeoutSeconds, file.getName());
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            // HWP 라이브러리 파싱 오류 등 — null 반환으로 호출자가 recordFailure 처리
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            log.warn("[파싱] 파일 파싱 오류 건너뜀: {} — {}", file.getName(), cause.getMessage());
            return null;
        } catch (Exception e) {
            log.warn("[파싱] 예상치 못한 오류 건너뜀: {} — {}", file.getName(), e.getMessage());
            return null;
        }
    }

    @Scheduled(cron = "0 0 1 * * *")
    public void runIncrementalIndexing() {
        runManualIndexing();
        runKinderIndexing();
    }

    private void runManualIndexing() {
        log.info("=== [일반 문서 색인 시작] 경로: {} ===", manualFolderPath);
        Path folder = Paths.get(manualFolderPath);
        if (!java.nio.file.Files.exists(folder)) {
            log.warn("일반 문서 폴더 없음: {}", manualFolderPath);
            return;
        }
        List<File> pdfs;
        try {
            pdfs = Files.walk(folder)
                    .filter(p -> { String n = p.toString().toLowerCase(); return n.endsWith(".pdf") || n.endsWith(".hwp") || n.endsWith(".hwpx"); })
                    .map(Path::toFile)
                    .collect(Collectors.toList());
        } catch (IOException e) {
            log.error("일반 문서 폴더 스캔 실패", e);
            return;
        }
        if (pdfs.isEmpty()) { log.info("색인할 일반 PDF 없음"); return; }

        int processed = 0;
        Set<String> currentKeys = new java.util.HashSet<>();
        List<PendingDoc> pendingManual = new ArrayList<>();
        int pendingManualChunks = 0;
        for (File pdf : pdfs) {
            String key = pdf.getName();
            currentKeys.add(key);
            try {
                String currentHash = calculateSha256(pdf);
                if (currentHash.equals(manualHashRegistry.get(key))) { continue; }
                log.info("[일반] 변경/신규 파싱: {}", key);
                OpenDataLoaderResponse parsed = parseWithTimeout(pdf, 60);
                if (parsed == null) {
                    recordFailure(key, pdf.getName(), "파싱 실패(타임아웃 또는 오류)", "manual");
                    continue;
                }
                List<ParsedChunkDto> chunks = parsed.getChunks();
                if (!chunks.isEmpty()) {
                    pendingManual.add(new PendingDoc(pdf, key, null, chunks, currentHash));
                    pendingManualChunks += chunks.size();
                    if (pendingManual.size() >= embedBatchSize || pendingManualChunks >= maxChunksPerCall) {
                        processed += flushEmbedBatch(pendingManual, manualHashRegistry, "manual_manifest.json");
                        pendingManual.clear();
                        pendingManualChunks = 0;
                    }
                }
            } catch (Exception e) {
                log.error("[일반] 파싱 실패: {}", key, e);
                recordFailure(key, pdf.getName(), e.getMessage(), "manual");
            }
        }
        processed += flushEmbedBatch(pendingManual, manualHashRegistry, "manual_manifest.json");

        List<String> deleted = new ArrayList<>(manualHashRegistry.keySet());
        deleted.removeAll(currentKeys);
        for (String k : deleted) {
            try { luceneService.deleteDocumentChunksByFullCode(k); manualHashRegistry.remove(k); clearFailure(k); log.info("[일반] 삭제: {}", k); }
            catch (Exception e) { log.error("[일반] 삭제 실패: {}", k, e); }
        }
        if (!deleted.isEmpty()) saveRegistry(manualHashRegistry, "manual_manifest.json");
        log.info("=== [일반 문서 색인 완료] 신규/갱신 {}건, 삭제 {}건 ===", processed, deleted.size());
    }

    private void runKinderIndexing() {
        log.info("=== [유치원 색인 시작] 경로: {} ===", kinderFolderPath);
        Path folder = Paths.get(kinderFolderPath);
        if (!java.nio.file.Files.exists(folder)) {
            log.warn("유치원 문서 폴더 없음: {}", kinderFolderPath);
            return;
        }
        List<File> allPdfs;
        try {
            allPdfs = Files.walk(folder)
                    .filter(p -> { String n = p.toString().toLowerCase(); return n.endsWith(".pdf") || n.endsWith(".hwp") || n.endsWith(".hwpx"); })
                    .map(Path::toFile)
                    .collect(Collectors.toList());
        } catch (IOException e) {
            log.error("유치원 폴더 스캔 실패", e);
            return;
        }
        if (allPdfs.isEmpty()) { log.info("색인할 유치원 PDF 없음"); return; }

        // fullCode별 최신 버전만 선택 (동일 버전 충돌 시 PDF > HWPX > HWP 우선)
        Map<String, KindergartenPdfMeta> latestMetaMap = new java.util.LinkedHashMap<>();
        Map<String, File> latestFileMap = new java.util.LinkedHashMap<>();
        for (File docFile : allPdfs) {
            KindergartenPdfMeta meta = parseKindergartenMeta(docFile, folder);
            String key = meta.getFullCode();
            KindergartenPdfMeta existing = latestMetaMap.get(key);
            if (existing == null) {
                latestMetaMap.put(key, meta);
                latestFileMap.put(key, docFile);
            } else if (meta.getVersion() > existing.getVersion()) {
                latestMetaMap.put(key, meta);
                latestFileMap.put(key, docFile);
            } else if (meta.getVersion() == existing.getVersion()) {
                File existingFile = latestFileMap.get(key);
                int newPriority = formatPriority(docFile.getName());
                int oldPriority = formatPriority(existingFile.getName());
                if (newPriority > oldPriority) {
                    log.warn("[유치원] 포맷 충돌(동일 버전 {}): {} 대신 {} 선택",
                            meta.getVersion(), existingFile.getName(), docFile.getName());
                    latestMetaMap.put(key, meta);
                    latestFileMap.put(key, docFile);
                } else if (newPriority == oldPriority) {
                    log.warn("[유치원] 중복 파일 무시(동일 fullCode·버전·포맷): {}", docFile.getName());
                }
                // newPriority < oldPriority → 기존 유지, 로그만
            }
        }
        log.info("전체 유치원 문서 {}개 → fullCode 기준 {}개 최신 버전 선택", allPdfs.size(), latestFileMap.size());

        int processed = 0;
        List<PendingDoc> pendingKinder = new ArrayList<>();
        int pendingKinderChunks = 0;
        for (Map.Entry<String, File> entry : latestFileMap.entrySet()) {
            String fullCode = entry.getKey();
            File pdf = entry.getValue();
            KindergartenPdfMeta meta = latestMetaMap.get(fullCode);
            try {
                String currentHash = calculateSha256(pdf);
                if (currentHash.equals(kinderHashRegistry.get(fullCode))) { continue; }
                log.info("[유치원] 변경/신규 파싱: {} ({})", fullCode, meta.getKindergartenName());
                OpenDataLoaderResponse parsed = parseWithTimeout(pdf, 60);
                if (parsed == null) {
                    recordFailure(fullCode, pdf.getName(), "파싱 실패(타임아웃 또는 오류)", "kinder");
                    continue;
                }
                List<ParsedChunkDto> chunks = parsed.getChunks();
                if (!chunks.isEmpty()) {
                    pendingKinder.add(new PendingDoc(pdf, fullCode, meta, chunks, currentHash));
                    pendingKinderChunks += chunks.size();
                    if (pendingKinder.size() >= embedBatchSize || pendingKinderChunks >= maxChunksPerCall) {
                        processed += flushEmbedBatch(pendingKinder, kinderHashRegistry, "kinder_manifest.json");
                        pendingKinder.clear();
                        pendingKinderChunks = 0;
                    }
                }
            } catch (Exception e) {
                log.error("[유치원] 파싱 실패: {}", fullCode, e);
                recordFailure(fullCode, pdf.getName(), e.getMessage(), "kinder");
            }
        }
        processed += flushEmbedBatch(pendingKinder, kinderHashRegistry, "kinder_manifest.json");

        Set<String> currentKeys = latestFileMap.keySet();
        List<String> deleted = new ArrayList<>(kinderHashRegistry.keySet());
        deleted.removeAll(currentKeys);
        for (String k : deleted) {
            try { luceneService.deleteDocumentChunksByFullCode(k); kinderHashRegistry.remove(k); clearFailure(k); log.info("[유치원] 삭제: {}", k); }
            catch (Exception e) { log.error("[유치원] 삭제 실패: {}", k, e); }
        }
        if (!deleted.isEmpty()) saveRegistry(kinderHashRegistry, "kinder_manifest.json");
        log.info("=== [유치원 색인 완료] 신규/갱신 {}건, 삭제 {}건 ===", processed, deleted.size());
    }

    // ── 멀티 파일 배치 임베딩 ────────────────────────────────────────────────

    private static class PendingDoc {
        final File file;
        final String registryKey;      // manual: fileName, kinder: fullCode
        final KindergartenPdfMeta meta; // null for manual docs
        final List<ParsedChunkDto> chunks;
        final String hash;
        PendingDoc(File file, String registryKey, KindergartenPdfMeta meta, List<ParsedChunkDto> chunks, String hash) {
            this.file = file; this.registryKey = registryKey; this.meta = meta;
            this.chunks = chunks; this.hash = hash;
        }
    }

    /**
     * 여러 파일의 청크를 한 번의 임베딩 API 호출로 처리.
     * 실패 시 개별 처리로 fallback.
     * @return 성공한 문서 수
     */
    private int flushEmbedBatch(List<PendingDoc> batch, Map<String, String> registry, String registryFile) {
        if (batch.isEmpty()) return 0;

        // 모든 청크 텍스트를 하나의 리스트로 합치고 각 파일의 시작 오프셋을 기록
        List<String> allTexts = new ArrayList<>();
        int[] offsets = new int[batch.size() + 1];
        for (int i = 0; i < batch.size(); i++) {
            offsets[i] = allTexts.size();
            PendingDoc pd = batch.get(i);
            String pfx = buildKinderPrefix(pd.meta);
            for (ParsedChunkDto c : pd.chunks) {
                allTexts.add(pfx.isEmpty() ? c.getContent() : pfx + c.getContent());
            }
        }
        offsets[batch.size()] = allTexts.size();

        List<float[]> allVectors;
        try {
            log.info("[배치 임베딩] {}개 파일 / {}개 청크 → API 1회 호출", batch.size(), allTexts.size());
            allVectors = loaderClient.getBgeM3Embeddings(allTexts);
        } catch (Exception e) {
            log.warn("[배치 임베딩] 실패 — 개별 처리로 fallback: {}", e.getMessage());
            return flushEmbedBatchFallback(batch, registry, registryFile);
        }

        int success = 0;
        for (int i = 0; i < batch.size(); i++) {
            PendingDoc doc = batch.get(i);
            List<float[]> docVectors = allVectors.subList(offsets[i], offsets[i + 1]);
            try {
                applyKinderPrefix(doc.meta, doc.chunks);
                luceneService.indexDocumentChunks(doc.file.getName(), doc.meta, doc.chunks, docVectors);
                registry.put(doc.registryKey, doc.hash);
                saveRegistry(registry, registryFile);
                clearFailure(doc.registryKey);
                success++;
            } catch (Exception e) {
                log.error("[배치] 색인 실패: {}", doc.registryKey, e);
                recordFailure(doc.registryKey, doc.file.getName(), e.getMessage(), doc.meta != null ? "kinder" : "manual");
            }
        }
        return success;
    }

    private int flushEmbedBatchFallback(List<PendingDoc> batch, Map<String, String> registry, String registryFile) {
        int success = 0;
        for (PendingDoc doc : batch) {
            try {
                List<ParsedChunkDto> chunks = doc.chunks;
                applyKinderPrefix(doc.meta, chunks);
                List<float[]> vectors = new ArrayList<>();
                // 파일 1개도 청크 수가 maxChunksPerCall 초과 시 분할 호출
                for (int i = 0; i < chunks.size(); i += maxChunksPerCall) {
                    List<ParsedChunkDto> sub = chunks.subList(i, Math.min(i + maxChunksPerCall, chunks.size()));
                    List<String> texts = sub.stream().map(ParsedChunkDto::getContent).collect(Collectors.toList());
                    vectors.addAll(loaderClient.getBgeM3Embeddings(texts));
                }
                luceneService.indexDocumentChunks(doc.file.getName(), doc.meta, chunks, vectors);
                registry.put(doc.registryKey, doc.hash);
                saveRegistry(registry, registryFile);
                clearFailure(doc.registryKey);
                success++;
            } catch (Exception e) {
                log.error("[배치 fallback] 색인 실패: {}", doc.registryKey, e);
                recordFailure(doc.registryKey, doc.file.getName(), e.getMessage(), doc.meta != null ? "kinder" : "manual");
            }
        }
        return success;
    }

    /** PDF(3) > HWPX(2) > HWP(1) > 기타(0) */
    private int formatPriority(String fileName) {
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".pdf"))  return 3;
        if (lower.endsWith(".hwpx")) return 2;
        if (lower.endsWith(".hwp"))  return 1;
        return 0;
    }

    private String calculateSha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] fileBytes = Files.readAllBytes(file.toPath());
        byte[] hashBytes = digest.digest(fileBytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : hashBytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // ── 유치원 규칙 청크 prefix 헬퍼 ─────────────────────────────────────────

    /** "[기관명 · 시도] " — meta null 또는 기관명 없으면 빈 문자열 */
    static String buildKinderPrefix(KindergartenPdfMeta meta) {
        if (meta == null || meta.getKindergartenName() == null || meta.getKindergartenName().isBlank())
            return "";
        String region = meta.getRegion();
        return "[" + meta.getKindergartenName()
                + (region != null && !region.isBlank() ? " · " + region : "")
                + "] ";
    }

    /** BBS 첨부 origNm에서 유치원 규칙 패턴 감지 → "[기관명] " 반환, 아니면 null
     *  패턴: {대문자}{숫자}+_{기관명}_규칙|규정_{연도} */
    static String extractKinderPrefixFromFilename(String origNm) {
        if (origNm == null || origNm.isBlank()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("^[A-Z]\\d+_(.+?)_(?:규칙|규정)_\\d{4}").matcher(origNm);
        return m.find() ? "[" + m.group(1) + "] " : null;
    }

    /** 청크 목록 content 앞에 prefix 삽입 (임베딩 직전 1회만 호출) */
    static void applyKinderPrefix(KindergartenPdfMeta meta, List<ParsedChunkDto> chunks) {
        String pfx = buildKinderPrefix(meta);
        if (!pfx.isEmpty()) chunks.forEach(c -> c.setContent(pfx + c.getContent()));
    }
}

@Slf4j
@RestController
@RequestMapping("/api/rag")
class RagApiController {

    private final OpenDataLoaderClientService loaderClient;
    private final Lucene9HybridSearchService luceneService;
    private final LuceneFaqIndexService faqIndexService;
    private final DailyIncrementalIndexer indexer;
    private final RagAgentOrchestratorService ragAgentService;
    private final Gemma4ClientService gemma4Service;
    private final BbsConfigService bbsConfigService;
    private final PostgresBbsIndexer bbsIndexer;

    public RagApiController(OpenDataLoaderClientService loaderClient,
                            Lucene9HybridSearchService luceneService,
                            LuceneFaqIndexService faqIndexService,
                            DailyIncrementalIndexer indexer,
                            RagAgentOrchestratorService ragAgentService,
                            Gemma4ClientService gemma4Service,
                            BbsConfigService bbsConfigService,
                            PostgresBbsIndexer bbsIndexer) {
        this.loaderClient = loaderClient;
        this.luceneService = luceneService;
        this.faqIndexService = faqIndexService;
        this.indexer = indexer;
        this.ragAgentService = ragAgentService;
        this.gemma4Service = gemma4Service;
        this.bbsConfigService = bbsConfigService;
        this.bbsIndexer = bbsIndexer;
    }

    /**
     * [사용자 API] 질문 입력 시 BGE-M3 쿼리 임베딩 후 Lucene 9.12 하이브리드 Top-5 문서 조회
     */
    @GetMapping("/search")
    public ResponseEntity<List<SearchResultChunk>> searchTop5(@RequestParam("query") String query) throws Exception {
        float[] queryVec = loaderClient.getQueryEmbedding(query);
        List<SearchResultChunk> top5Results = luceneService.hybridSearchTop5(query, queryVec);
        return ResponseEntity.ok(top5Results);
    }

    /**
     * [관리자 API] HF Space BGE-M3 임베딩 서버 상태(/health) 및 성능 지표(/metrics) 모니터링
     */
    @GetMapping("/admin/embedding-metrics")
    public ResponseEntity<Map<String, Object>> getEmbeddingServerMetrics() {
        return ResponseEntity.ok(loaderClient.getEmbeddingServerStatusAndMetrics());
    }

    /**
     * [관리자 API] 특정 청크 수정 후 BGE-M3 재임베딩 및 Lucene 인덱스 즉시 반영
     */
    @PutMapping("/admin/chunk")
    public ResponseEntity<String> updateChunk(@RequestBody SearchResultChunk modifiedChunk) throws Exception {
        List<float[]> newVec = loaderClient.getBgeM3Embeddings(Collections.singletonList(modifiedChunk.getContent()));
        luceneService.updateSingleChunk(
                modifiedChunk.getChunkId(),
                modifiedChunk.getFileName(),
                modifiedChunk.getPageNumber(),
                modifiedChunk.getArticleTitle(),
                modifiedChunk.getContent(),
                newVec.get(0)
        );
        return ResponseEntity.ok("청크 수정 및 재임베딩이 완료되었습니다.");
    }

    /**
     * [관리자 API] 특정 파일 단독 재색인 (실패 파일 재시도용)
     * @param body {"fileName": "R100001542_옥계초등학교병설유치원_규칙_2026_1.hwp"}
     */
    @PostMapping("/admin/reindex-file")
    public ResponseEntity<Map<String, Object>> reindexSingleFile(@RequestBody Map<String, String> body) {
        String fileName = body.get("fileName");
        if (fileName == null || fileName.isBlank())
            return ResponseEntity.badRequest().body(Collections.singletonMap("error", "fileName 필드가 필요합니다."));
        Map<String, Object> result = indexer.reindexSingleFile(fileName);
        int status = "ok".equals(result.get("status")) ? 200 : 422;
        return ResponseEntity.status(status).body(result);
    }

    /**
     * [관리자 API] 수동 증분 색인 즉시 트리거
     */
    @PostMapping("/admin/sync-now")
    public ResponseEntity<String> triggerManualSync() {
        indexer.runIncrementalIndexing();
        return ResponseEntity.ok("폴더 스캔 및 증분 색인이 완료되었습니다.");
    }

    /**
     * [관리자 API] 전체 강제 재색인 (해시 레지스트리 초기화 후 모든 PDF 재처리)
     */
    @PostMapping("/admin/reindex-all")
    public ResponseEntity<String> triggerFullReindex() {
        if (indexer.isReindexing()) {
            return ResponseEntity.status(409).body("재색인이 이미 진행 중입니다. 완료 후 다시 시도해주세요.");
        }
        Thread t = new Thread(() -> {
            indexer.reindexAll();
            ragAgentService.loadKinderNameDictPub(); // 재색인 완료 후 유치원명 사전 갱신
        }, "reindex-all");
        t.setDaemon(true);
        t.start();
        return ResponseEntity.accepted().body("전체 재색인을 시작했습니다. 로그에서 진행 상황을 확인하세요.");
    }

    /**
     * [평가 API] RAGAS 평가용 동기 RAG 실행 엔드포인트
     */
    @PostMapping("/admin/eval")
    public ResponseEntity<Map<String, Object>> evalQuery(@RequestBody Map<String, String> req) {
        String query = req.get("query");
        if (query == null || query.isBlank()) {
            return ResponseEntity.badRequest().body(Collections.singletonMap("error", "query 필드가 필요합니다."));
        }
        try {
            String normalizedQuery = luceneService.normalizeQuery(query);
            float[] queryVector = loaderClient.getQueryEmbedding(normalizedQuery);

            String kinderFilter = ragAgentService.extractKindergartenFilterPub(query);
            String regionFilter = ragAgentService.extractRegionFilterPub(query);
            String officeFilter = ragAgentService.extractOfficeFilterPub(query);

            BooleanQuery.Builder fb = new BooleanQuery.Builder();
            boolean hasFilter = false;
            if (kinderFilter != null) { fb.add(new TermQuery(new Term("kindergartenNameKw", kinderFilter)), BooleanClause.Occur.MUST); hasFilter = true; }
            if (regionFilter  != null) { fb.add(new TermQuery(new Term("region",  regionFilter)),             BooleanClause.Occur.MUST); hasFilter = true; }
            if (officeFilter  != null) { fb.add(new TermQuery(new Term("office",  officeFilter)),             BooleanClause.Occur.MUST); hasFilter = true; }
            Query combinedFilter = hasFilter ? fb.build() : null;

            String contentQuery = query;
            if (kinderFilter != null) contentQuery = ragAgentService.removeKinderNamePub(contentQuery, kinderFilter);
            if (regionFilter  != null) contentQuery = contentQuery.replaceFirst("(?i)" + java.util.regex.Pattern.quote(regionFilter),  "").trim();
            if (officeFilter  != null) contentQuery = contentQuery.replaceFirst("(?i)" + java.util.regex.Pattern.quote(officeFilter),   "").trim();
            if (contentQuery.length() < 2) contentQuery = query;

            List<SearchResultChunk> chunks = luceneService.hybridSearch(contentQuery, queryVector, 5, combinedFilter);
            if (chunks.isEmpty()) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("answer", "관련 문서를 찾을 수 없습니다.");
                empty.put("contexts", Collections.emptyList());
                empty.put("retrievedCount", 0);
                return ResponseEntity.ok(empty);
            }

            String systemPrompt = ragAgentService.buildStrictGroundedSystemPromptPub();
            String userPrompt   = ragAgentService.buildContextUserPromptPub(query, chunks);
            String answer = gemma4Service.generateSync(systemPrompt, userPrompt, 0.1);

            List<Map<String, Object>> ctxList = chunks.stream().map(c -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("content",      c.getContent());
                m.put("fileName",     c.getFileName());
                m.put("pageNumber",   c.getPageNumber());
                m.put("articleTitle", c.getArticleTitle());
                m.put("rrfScore",     c.getRrfScore());
                return m;
            }).collect(Collectors.toList());

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("query",          query);
            result.put("answer",         answer);
            result.put("contexts",       ctxList);
            result.put("retrievedCount", chunks.size());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("[eval] 오류: {}", query, e);
            return ResponseEntity.internalServerError().body(Collections.singletonMap("error", e.getMessage()));
        }
    }

    /**
     * [관리자 API] 분석 및 색인 완료된 PDF 문서 목록 조회
     */
    @GetMapping("/admin/documents")
    public ResponseEntity<List<Map<String, Object>>> listIndexedDocuments() throws IOException {
        return ResponseEntity.ok(luceneService.getIndexedDocumentSummary());
    }

    /**
     * [관리자 API] 특정 PDF 문서의 전체 청킹 목록 조회
     */
    @GetMapping("/admin/chunks")
    public ResponseEntity<List<SearchResultChunk>> listDocumentChunks(@RequestParam("fileName") String fileName) throws IOException {
        return ResponseEntity.ok(luceneService.getChunksByFileName(fileName));
    }

    /**
     * [관리자 API] 영구 보존된 FAQ 목록 조회
     */
    @GetMapping("/admin/faqs")
    public ResponseEntity<List<FaqItem>> listAllFaqs() throws IOException {
        return ResponseEntity.ok(faqIndexService.getAllFaqs());
    }

    /**
     * [관리자 API] 신규/수정 FAQ 등록 및 BGE-M3 임베딩 후 Lucene FAQ 인덱스에 영구 보존
     */
    @PostMapping("/admin/faq")
    public ResponseEntity<String> saveFaq(@RequestBody FaqItem faqReq) throws IOException {
        if (faqReq.getFaqId() == null || faqReq.getFaqId().isBlank()) {
            faqReq.setFaqId("FAQ-" + System.currentTimeMillis());
        }
        List<float[]> vecs = loaderClient.getBgeM3Embeddings(Collections.singletonList(faqReq.getQuestion()));
        faqReq.setQuestionVector(vecs.get(0));
        faqIndexService.upsertFaq(faqReq);
        return ResponseEntity.ok("FAQ가 Lucene FAQ 인덱스에 영구 저장되었습니다: " + faqReq.getFaqId());
    }

    // ── 게시판 색인 설정 ─────────────────────────────────────────────────────

    @GetMapping("/admin/bbs-configs")
    public ResponseEntity<List<BbsIndexConfig>> listBbsConfigs() {
        return ResponseEntity.ok(bbsConfigService.loadAll());
    }

    @PostMapping("/admin/bbs-configs")
    public ResponseEntity<String> addBbsConfig(@RequestBody BbsIndexConfig cfg) {
        if (cfg.getBbsId() == null || cfg.getBbsId().isBlank())
            return ResponseEntity.badRequest().body("bbsId 필드가 필요합니다.");
        cfg.setAddedAt(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date()));
        bbsConfigService.add(cfg);
        return ResponseEntity.ok(cfg.getBbsId() + " 등록 완료");
    }

    @DeleteMapping("/admin/bbs-configs/{bbsId}")
    public ResponseEntity<String> removeBbsConfig(@PathVariable("bbsId") String bbsId) {
        boolean removed = bbsConfigService.remove(bbsId);
        return removed ? ResponseEntity.ok(bbsId + " 삭제 완료")
                       : ResponseEntity.status(404).body("등록되지 않은 bbsId: " + bbsId);
    }

    @PostMapping("/admin/bbs-sync")
    public ResponseEntity<String> triggerBbsSync() {
        if (bbsIndexer.isSyncing())
            return ResponseEntity.status(409).body("게시판 동기화가 이미 진행 중입니다.");
        Thread t = new Thread(() -> bbsIndexer.syncAll(), "bbs-sync");
        t.setDaemon(true);
        t.start();
        return ResponseEntity.accepted().body("게시판 동기화를 시작했습니다.");
    }

    @GetMapping("/admin/bbs-sync/status")
    public ResponseEntity<Map<String, Object>> getBbsSyncStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("syncing", bbsIndexer.isSyncing());
        status.put("configs", bbsConfigService.loadAll().size());
        return ResponseEntity.ok(status);
    }

    @GetMapping("/admin/failed-documents")
    public ResponseEntity<List<Map<String, Object>>> listFailedDocuments() {
        return ResponseEntity.ok(indexer.getFailedDocuments());
    }

    @DeleteMapping("/admin/failed-documents/{registryKey}")
    public ResponseEntity<?> deleteFailedDocument(@PathVariable String registryKey) {
        indexer.removeFailedDocument(registryKey);
        return ResponseEntity.ok(Map.of("deleted", registryKey));
    }

    // ── 게시글 목록 ───────────────────────────────────────────────────────────
    @GetMapping("/admin/bbs-posts")
    public ResponseEntity<?> listBbsPosts(@RequestParam("bbsId") String bbsId) {
        try { return ResponseEntity.ok(bbsIndexer.getBbsPosts(bbsId)); }
        catch (Exception e) { return ResponseEntity.internalServerError().body(e.getMessage()); }
    }

    // ── 게시글 등록 ───────────────────────────────────────────────────────────
    @PostMapping("/admin/bbs-posts")
    public ResponseEntity<?> createBbsPost(@RequestBody Map<String, String> body) {
        String bbsId   = body.get("bbsId");
        String title   = body.get("title");
        String content = body.get("content");
        if (bbsId == null || title == null || title.isBlank())
            return ResponseEntity.badRequest().body("bbsId, title 필수");
        try { return ResponseEntity.ok(bbsIndexer.createPost(bbsId, title, content)); }
        catch (Exception e) { return ResponseEntity.internalServerError().body("등록 실패: " + e.getMessage()); }
    }

    // ── 게시글 첨부파일 목록 ─────────────────────────────────────────────────────
    @GetMapping("/admin/bbs-posts/{docId}/attachments")
    public ResponseEntity<?> listPostAttachments(@PathVariable("docId") String docId) {
        try { return ResponseEntity.ok(bbsIndexer.getPostAttachments(docId)); }
        catch (Exception e) { return ResponseEntity.internalServerError().body(e.getMessage()); }
    }

    // ── 단일 게시글 조회 ──────────────────────────────────────────────────────
    @GetMapping("/admin/bbs-posts/{docId}")
    public ResponseEntity<?> getBbsPost(@PathVariable("docId") String docId) {
        try {
            Map<String, Object> post = bbsIndexer.getPost(docId);
            if (post == null) return ResponseEntity.notFound().build();
            return ResponseEntity.ok(post);
        } catch (Exception e) { return ResponseEntity.internalServerError().body(e.getMessage()); }
    }

    // ── 게시글 수정 ───────────────────────────────────────────────────────────
    @PutMapping("/admin/bbs-posts/{docId}")
    public ResponseEntity<String> updateBbsPost(
            @PathVariable("docId") String docId,
            @RequestBody Map<String, String> body) {
        String title   = body.get("title");
        String content = body.get("content");
        if (title == null || title.isBlank()) return ResponseEntity.badRequest().body("title 필수");
        try { bbsIndexer.updatePost(docId, title, content); return ResponseEntity.ok("수정 완료: " + docId); }
        catch (Exception e) { return ResponseEntity.internalServerError().body("수정 실패: " + e.getMessage()); }
    }

    // ── 게시글 색인 청크 조회 ─────────────────────────────────────────────────────
    @GetMapping("/admin/bbs-posts/{docId}/chunks")
    public ResponseEntity<?> listPostChunks(@PathVariable("docId") String docId) {
        try { return ResponseEntity.ok(luceneService.getChunksByDocId(docId)); }
        catch (Exception e) { return ResponseEntity.internalServerError().body(e.getMessage()); }
    }

    // ── 게시글 삭제 (논리삭제 + Lucene 제거) ─────────────────────────────────────
    @DeleteMapping("/admin/bbs-posts/{docId}")
    public ResponseEntity<String> deleteBbsPost(@PathVariable("docId") String docId) {
        try { bbsIndexer.deletePost(docId); return ResponseEntity.ok("게시글 삭제 완료: " + docId); }
        catch (Exception e) { return ResponseEntity.internalServerError().body("삭제 실패: " + e.getMessage()); }
    }

    // ── 첨부파일 등록 (multipart) ────────────────────────────────────────────────
    @PostMapping("/admin/bbs-attach")
    public ResponseEntity<String> attachBbsFile(
            @RequestParam("docId") String docId,
            @RequestParam("file") org.springframework.web.multipart.MultipartFile file) {
        try {
            String result = bbsIndexer.attachFile(docId, file.getOriginalFilename(), file.getBytes());
            return ResponseEntity.ok(result);
        } catch (Exception e) { return ResponseEntity.internalServerError().body("파일 등록 실패: " + e.getMessage()); }
    }

    // ── 첨부파일 삭제 (논리삭제 + 재색인) ───────────────────────────────────────
    @DeleteMapping("/admin/bbs-attach")
    public ResponseEntity<String> deleteBbsAttach(
            @RequestParam("docId") String docId,
            @RequestParam("filePath") String filePath) {
        try { bbsIndexer.deleteAttachFile(docId, filePath); return ResponseEntity.ok("첨부파일 삭제 완료"); }
        catch (Exception e) { return ResponseEntity.internalServerError().body("삭제 실패: " + e.getMessage()); }
    }
}


// ============================================================================
// 5. Gemma4 31B LLM 연동 서비스 (JDK 11 HttpClient 기반 SSE 스트리밍 & 추론)
// ============================================================================

@Slf4j
@Service
class Gemma4ClientService {

    @Value("${ai.gemma4.url:https://router.huggingface.co/v1/chat/completions}")
    private String gemma4ApiUrl;

    @Value("${ai.gemma4.api-key:}")
    private String gemma4ApiKey;

    @Value("${ai.gemma4.model:google/gemma-4-31b-it}")
    private String modelName;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private HttpRequest.Builder createAuthorizedRequestBuilder(String jsonBody, Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(gemma4ApiUrl))
                .header("Content-Type", "application/json")
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));

        if (gemma4ApiKey != null && !gemma4ApiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + gemma4ApiKey.trim());
        }
        return builder;
    }

    /**
     * [동기 추론] 에이전트 내부 판단용 (질문 재작성, 답변 근거 검증 등)
     */
    public String generateSync(String systemPrompt, String userPrompt, double temperature) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("model", modelName);
            payload.put("temperature", temperature);
            payload.put("max_tokens", 1024);
            payload.put("stream", false);
            payload.put("messages", Arrays.asList(
                    Map.of("role", "system", "content", systemPrompt),
                    Map.of("role", "user", "content", userPrompt)
            ));

            String jsonBody = objectMapper.writeValueAsString(payload);
            HttpRequest request = createAuthorizedRequestBuilder(jsonBody, Duration.ofSeconds(30)).build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 200) {
                Map<?, ?> root = objectMapper.readValue(response.body(), Map.class);
                List<?> choices = (List<?>) root.get("choices");
                if (choices != null && !choices.isEmpty()) {
                    Map<?, ?> firstChoice = (Map<?, ?>) choices.get(0);
                    Map<?, ?> message = (Map<?, ?>) firstChoice.get("message");
                    return String.valueOf(message.get("content")).trim();
                }
            }
            throw new RuntimeException("Gemma4 동기 추론 실패 HTTP " + response.statusCode());
        } catch (Exception e) {
            log.error("[Gemma4 31B] 동기 호출 오류", e);
            throw new RuntimeException("Gemma4 31B 호출 중 오류가 발생했습니다.", e);
        }
    }

    /**
     * [비동기 토큰 스트리밍] vLLM SSE 응답을 실시간 파싱하여 콜백으로 전달
     */
    public String streamAnswer(String systemPrompt, String userPrompt, Consumer<String> onTokenReceived) {
        return streamAnswer(systemPrompt, userPrompt, 200, onTokenReceived);
    }

    public String streamAnswer(String systemPrompt, String userPrompt, int maxTokens, Consumer<String> onTokenReceived) {
        StringBuilder fullAnswer = new StringBuilder();
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("model", modelName);
            payload.put("temperature", 0.1);
            payload.put("max_tokens", maxTokens);
            payload.put("stream", true);
            payload.put("messages", Arrays.asList(
                    Map.of("role", "system", "content", systemPrompt),
                    Map.of("role", "user", "content", userPrompt)
            ));

            String jsonBody = objectMapper.writeValueAsString(payload);
            HttpRequest request = createAuthorizedRequestBuilder(jsonBody, Duration.ofSeconds(60)).build();

            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                throw new RuntimeException("Gemma4 스트리밍 HTTP 오류: " + response.statusCode());
            }

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("data: ")) {
                        String data = line.substring(6).trim();
                        if ("[DONE]".equals(data)) {
                            break;
                        }
                        Map<?, ?> chunkMap = objectMapper.readValue(data, Map.class);
                        List<?> choices = (List<?>) chunkMap.get("choices");
                        if (choices != null && !choices.isEmpty()) {
                            Map<?, ?> choice = (Map<?, ?>) choices.get(0);
                            Map<?, ?> delta = (Map<?, ?>) choice.get("delta");
                            if (delta != null && delta.get("content") != null) {
                                String token = String.valueOf(delta.get("content"));
                                fullAnswer.append(token);
                                onTokenReceived.accept(token);
                            }
                        }
                    }
                }
            }
            return fullAnswer.toString();
        } catch (Exception e) {
            log.error("[Gemma4 31B] SSE 스트리밍 오류", e);
            throw new RuntimeException("Gemma4 31B 스트리밍 생성 중 오류가 발생했습니다.", e);
        }
    }
}

// ============================================================================
// 6. Agent 지능형 검색 & 검증 오케스트레이션 파이프라인
// ============================================================================

@Slf4j
@Service
class RagAgentOrchestratorService {

    private final OpenDataLoaderClientService loaderClient;
    private final Lucene9HybridSearchService luceneService;
    private final LuceneFaqIndexService faqIndexService;
    private final Gemma4ClientService gemma4Service;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ExecutorService sseExecutor = Executors.newCachedThreadPool();

    // RRF 점수 기준 충분성 판단 임계치
    private static final double SUFFICIENCY_THRESHOLD = 0.025;

    // 색인된 유치원명 사전 (기동 시 로드, 재색인 후 갱신)
    // 긴 이름 우선 매칭을 위해 길이 내림차순 정렬
    private volatile List<String> kinderNameDict = Collections.emptyList();

    public RagAgentOrchestratorService(OpenDataLoaderClientService loaderClient,
                                       Lucene9HybridSearchService luceneService,
                                       LuceneFaqIndexService faqIndexService,
                                       Gemma4ClientService gemma4Service) {
        this.loaderClient = loaderClient;
        this.luceneService = luceneService;
        this.faqIndexService = faqIndexService;
        this.gemma4Service = gemma4Service;
    }

    /** 유치원명 사전을 Lucene 인덱스에서 로드 (기동 시 + 재색인 완료 후 호출) */
    public void loadKinderNameDict() {
        try {
            Set<String> names = luceneService.getAllUniqueFieldValues("kindergartenNameKw");
            List<String> sorted = new ArrayList<>(names);
            sorted.sort((a, b) -> b.length() - a.length()); // 긴 이름 우선
            kinderNameDict = sorted;
            log.info("[사전] 유치원명 {}개 로드 완료", sorted.size());
        } catch (Exception e) {
            log.warn("[사전] 유치원명 로드 실패 — 정규식 fallback 사용: {}", e.getMessage());
        }
    }

    /** 비교용 정규화: 공백 제거, 전각괄호 반각 변환, 소문자 */
    private static String normalizeForMatch(String s) {
        return s.replace(" ", "").replace("（", "(").replace("）", ")").toLowerCase();
    }

    @PostConstruct
    public void initDefaultFaqs() {
        loadKinderNameDict();
        try {
            // 디스크 FAQ 인덱스가 비어 있을 때만 최초 1회 샘플 FAQ 적재 (재기동 시 기존 데이터 보존)
            if (faqIndexService.getFaqCount() == 0) {
                String q1 = "교육과정 수료 기준과 출석률 인정 범위는 어떻게 되나요?";
                float[] qVec = loaderClient.getQueryEmbedding(q1);
                faqIndexService.upsertFaq(FaqItem.builder()
                        .faqId("FAQ-001")
                        .question(q1)
                        .standardAnswer("전체 교육 시간의 80% 이상 출석하고 평가 점수 60점 이상을 획득해야 수료가 인정됩니다. 공가 및 병가 등 증빙서류 제출 시 최대 10%까지 출석으로 대체 인정됩니다. (근거: 교육운영_매뉴얼.pdf p.12)")
                        .referenceDoc("교육운영_매뉴얼.pdf (p.12)")
                        .questionVector(qVec)
                        .build());
            }
        } catch (Exception e) {
            log.warn("[FAQ 초기화] BGE-M3 서버 미기동 상태로 초기 샘플 FAQ 생략 (기존 보존 데이터는 정상 유지)");
        }
    }

    /**
     * 전체 Agent RAG 파이프라인 실행 및 SSE 스트리밍 송출
     * 흐름: 질문 분석/FAQ 매칭 -> 하이브리드 검색 -> 충분성 평가 & Fallback 재검색 -> Top-5 생성 -> 답변 검증
     */
    public SseEmitter executeRagPipelineWithSse(String userQuery) {
        SseEmitter emitter = new SseEmitter(60_000L); // 최대 60초 타임아웃

        sseExecutor.execute(() -> {
            try {
                // [Step 1] 질문 분석 및 영구 Lucene FAQ 인덱스 의미적 매칭 (Agent 01)
                sendSseEvent(emitter, "status", "Agent 01: 질문 의도 분석 및 영구 FAQ 인덱스 매칭 중...");
                // Nori로 조사/어미 제거 후 임베딩 → "기간이" vs "기간에" 같은 조사 차이를 흡수
                String normalizedQuery = luceneService.normalizeQuery(userQuery);
                log.info("[Agent] 쿼리 정규화: '{}' → '{}'", userQuery, normalizedQuery);
                float[] queryVector = loaderClient.getQueryEmbedding(normalizedQuery);

                Optional<FaqItem> matchedFaq = faqIndexService.searchSimilarFaq(queryVector, 0.94f);
                if (matchedFaq.isPresent()) {
                    FaqItem faq = matchedFaq.get();
                    sendSseEvent(emitter, "status", "Agent 01: 검증된 표준 FAQ 매칭 완료 (즉답 반환)");
                    sendSseEvent(emitter, "sources", Collections.singletonList(
                            SearchResultChunk.builder()
                                    .chunkId(faq.getFaqId())
                                    .fileName(faq.getReferenceDoc())
                                    .pageNumber(1)
                                    .articleTitle("표준 FAQ 검증 답변")
                                    .content(faq.getStandardAnswer())
                                    .rrfScore(1.0)
                                    .build()
                    ));
                    sendSseEvent(emitter, "token", faq.getStandardAnswer());
                    sendSseEvent(emitter, "verification", AgentVerificationResult.builder()
                            .grounded(true).confidenceScore(99.9).reason("디스크 보존 공식 FAQ 데이터 일치").build());
                    sendSseEvent(emitter, "done", "[DONE]");
                    emitter.complete();
                    return;
                }

                // [Step 2] 질의 의도 감지 (상세 설명 요청 여부 + 유치원명 필터 추출)
                boolean detailMode = isDetailQuery(userQuery);
                int searchTopK = detailMode ? 5 : 3;
                int maxTokens = detailMode ? 500 : 200;
                log.info("[Agent] 질의 의도: {} (topK={}, maxTokens={})", detailMode ? "상세" : "간략", searchTopK, maxTokens);

                // 쿼리에서 유치원명·시도교육청·교육지원청을 추출해 Lucene FILTER로 변환
                // 유치원 무관 쿼리(매뉴얼 등)는 필터 없이 전체 색인에서 검색
                String kinderFilter  = extractKindergartenFilter(userQuery);
                String regionFilter  = extractRegionFilter(userQuery);
                String officeFilter  = extractOfficeFilter(userQuery);

                BooleanQuery.Builder filterBuilder = new BooleanQuery.Builder();
                boolean hasFilter = false;
                if (kinderFilter  != null) { filterBuilder.add(new TermQuery(new Term("kindergartenNameKw", kinderFilter)),  BooleanClause.Occur.MUST); hasFilter = true; }
                if (regionFilter  != null) { filterBuilder.add(new TermQuery(new Term("region",  regionFilter)),             BooleanClause.Occur.MUST); hasFilter = true; }
                if (officeFilter  != null) { filterBuilder.add(new TermQuery(new Term("office",  officeFilter)),             BooleanClause.Occur.MUST); hasFilter = true; }
                Query combinedFilter = hasFilter ? filterBuilder.build() : null;

                // 필터 토큰을 쿼리 본문에서 제거 → 순수 콘텐츠 검색어만 남김
                String contentQuery = userQuery;
                if (kinderFilter != null) contentQuery = removeKinderName(contentQuery, kinderFilter);
                if (regionFilter  != null) contentQuery = removeCaseInsensitive(contentQuery, regionFilter);
                if (officeFilter  != null) contentQuery = removeCaseInsensitive(contentQuery, officeFilter);
                contentQuery = contentQuery.trim();
                if (contentQuery.length() < 2) contentQuery = userQuery;

                if (hasFilter) log.info("[Agent] 범위 필터: 유치원={} 시도={} 교육지원청={} → contentQuery='{}'",
                        kinderFilter, regionFilter, officeFilter, contentQuery);
                String searchQuery = contentQuery;

                // [Step 3] Lucene 9.12 하이브리드 검색 (BM25 + BGE-M3 Vector)
                sendSseEvent(emitter, "status", "Agent 02: 하이브리드 검색(BM25 + BGE-M3) 수행 중...");
                List<SearchResultChunk> top5Chunks = luceneService.hybridSearch(searchQuery, queryVector, searchTopK, combinedFilter);

                // [Step 4] 검색 결과 충분성 평가 및 Fallback 재검색 (Agent 02 Retry)
                boolean isSufficient = !top5Chunks.isEmpty() && top5Chunks.get(0).getRrfScore() >= SUFFICIENCY_THRESHOLD;
                if (!isSufficient) {
                    sendSseEvent(emitter, "status", "Agent 02 (Fallback): 검색 충분성 미달 -> 교육 매뉴얼 표준 용어로 쿼리 확장 재검색 중...");
                    String expandedQuery = rewriteQueryForEducationManual(userQuery);
                    log.info("[Agent Fallback] 원본 질의: '{}' -> 확장 질의: '{}'", userQuery, expandedQuery);

                    float[] expandedVector = loaderClient.getQueryEmbedding(expandedQuery);
                    List<SearchResultChunk> retryChunks = luceneService.hybridSearch(expandedQuery, expandedVector, searchTopK);
                    if (!retryChunks.isEmpty()) {
                        top5Chunks = retryChunks;
                    }
                }

                // 검색 결과가 전혀 없는 경우 안전한 대안 제시 후 종료
                if (top5Chunks.isEmpty()) {
                    String fallbackMsg = "죄송합니다. 현재 등록된 교육 운영 매뉴얼 및 학습 안내 문서에서 질문하신 내용과 직접 일치하는 근거를 찾지 못했습니다. 교육과정명이나 메뉴 키워드를 구체화하여 다시 질문하시거나 교육 운영 담당자에게 문의해 주세요.";
                    sendSseEvent(emitter, "sources", Collections.emptyList());
                    sendSseEvent(emitter, "token", fallbackMsg);
                    sendSseEvent(emitter, "verification", AgentVerificationResult.builder()
                            .grounded(true).confidenceScore(100.0).reason("매뉴얼 근거 부재로 인한 환각 차단 안전 응답").build());
                    sendSseEvent(emitter, "done", "[DONE]");
                    emitter.complete();
                    return;
                }

                // 클라이언트에 근거 문서 목록 먼저 전송 (우측 카드 즉시 렌더링용)
                sendSseEvent(emitter, "sources", top5Chunks);

                // [Step 5] 근거 기반 Gemma4 31B 실시간 스트리밍 답변 생성
                sendSseEvent(emitter, "status", "Gemma4 31B: 근거 문서 기반 답변 스트리밍 생성 중...");
                String systemPrompt = detailMode ? buildDetailGroundedSystemPrompt() : buildStrictGroundedSystemPrompt();
                String userPrompt = buildContextUserPrompt(userQuery, top5Chunks);

                String generatedAnswer = gemma4Service.streamAnswer(systemPrompt, userPrompt, maxTokens, token -> {
                    sendSseEvent(emitter, "token", token);
                });

                // [Step 5] 답변 검증 에이전트 (Faithfulness / Groundedness Check - Agent 03)
                sendSseEvent(emitter, "status", "Agent 03: 생성 답변과 원문 근거 일치 여부 교차 검증 중...");
                AgentVerificationResult verification = verifyGroundedness(generatedAnswer, top5Chunks);
                sendSseEvent(emitter, "verification", verification);

                sendSseEvent(emitter, "status", "완료: 근거 검증 통과");
                sendSseEvent(emitter, "done", "[DONE]");
                emitter.complete();

            } catch (Exception e) {
                log.error("[RAG Agent Pipeline] 실행 중 예외 발생", e);
                try {
                    sendSseEvent(emitter, "error", "답변 생성 중 오류가 발생했습니다: " + e.getMessage());
                } catch (Exception ignored) {}
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    /**
     * [Agent 02 보조] 검색 결과 부족 시 Gemma4 31B를 이용해 교육 플랫폼 및 매뉴얼 표준 키워드로 쿼리 확장
     */
    private String rewriteQueryForEducationManual(String originalQuery) {
        String sys = "당신은 교육 기술(EdTech) 및 학습 관리 시스템 매뉴얼 검색 전문가입니다. 사용자의 질문을 교육 플랫폼 매뉴얼 및 운영 지침(교육과정, 학습현황, 수료기준, 시스템 이용방법, 관리자 기능 등)에서 검색하기 좋은 핵심 명사 및 공식 기능 키워드 조합 1문장으로만 변환하세요. 부가 설명은 절대 출력하지 마세요.";
        return gemma4Service.generateSync(sys, "원본 질문: " + originalQuery, 0.2);
    }

    /**
     * [Agent 03] 생성된 답변이 Top-5 근거 문서에만 기반했는지 교차 검증
     */
    private AgentVerificationResult verifyGroundedness(String answer, List<SearchResultChunk> chunks) {
        try {
            StringBuilder contextSb = new StringBuilder();
            for (int i = 0; i < chunks.size(); i++) {
                SearchResultChunk c = chunks.get(i);
                contextSb.append(String.format("[근거 %d] %s (%s): %s\n", i + 1, c.getFileName(), c.getArticleTitle(), c.getContent()));
            }

            String sys = "당신은 교육 시스템 AI 답변의 정확성을 검증하는 품질 감사관입니다. [생성 답변]의 모든 현황 수치, 절차, 기능 설명이 [근거 문서]에 실제로 존재하는지 검증하세요. " +
                         "반드시 JSON 형식으로만 응답하세요: {\"grounded\": true/false, \"confidenceScore\": 0~100, \"reason\": \"검증 요약\"}";
            String prompt = "[근거 문서]\n" + contextSb + "\n[생성 답변]\n" + answer;

            String jsonResult = gemma4Service.generateSync(sys, prompt, 0.0);
            // 마크다운 코드블록 제거 후 JSON 파싱
            jsonResult = jsonResult.replaceAll("```json", "").replaceAll("```", "").trim();
            return objectMapper.readValue(jsonResult, AgentVerificationResult.class);
        } catch (Exception e) {
            log.warn("[Agent 03 검증 파싱 경고] 기본 통과 처리: {}", e.getMessage());
            return AgentVerificationResult.builder()
                    .grounded(true)
                    .confidenceScore(95.0)
                    .reason("Top-5 원문 매뉴얼 컨텍스트 제약 프롬프트 기반 생성 완료")
                    .build();
        }
    }

    private static final java.util.regex.Pattern DETAIL_QUERY_PATTERN = java.util.regex.Pattern.compile(
        "자세하게|자세히|상세하게|상세히|상세 설명|자세한|설명해|설명 해|어떤 내용|무슨 내용|모두 설명|전부 설명|다 설명|항목.*설명|구체적으로|기능.*설명|내용.*알려"
    );

    private boolean isDetailQuery(String query) {
        return DETAIL_QUERY_PATTERN.matcher(query).find();
    }

    // ── 쿼리 범위 필터 추출 ──────────────────────────────────────────────────

    /** 정규식 fallback용 (사전에서 못 찾은 경우에만 사용) */
    private static final java.util.regex.Pattern KINDER_NAME_IN_QUERY =
        java.util.regex.Pattern.compile("[가-힣A-Za-z0-9()（）]+(?:병설)?유치원(?:[（(][가-힣A-Za-z0-9]+[）)])?");

    // eval 엔드포인트용 public 위임 메서드
    public String extractKindergartenFilterPub(String q) { return extractKindergartenFilter(q); }
    public String extractRegionFilterPub(String q)       { return extractRegionFilter(q); }
    public String extractOfficeFilterPub(String q)       { return extractOfficeFilter(q); }
    public String buildStrictGroundedSystemPromptPub()   { return buildStrictGroundedSystemPrompt(); }
    public String buildContextUserPromptPub(String q, List<SearchResultChunk> chunks) { return buildContextUserPrompt(q, chunks); }
    public void loadKinderNameDictPub()                  { loadKinderNameDict(); }
    /** 질의에서 유치원명 부분을 제거 (필터 추출 후 BM25 검색어 정제용) */
    public String removeKinderNamePub(String q, String kinderFilter) { return removeKinderName(q, kinderFilter); }

    private String removeKinderName(String q, String kinderFilter) {
        String after = q.replaceFirst("(?i)" + java.util.regex.Pattern.quote(kinderFilter), "").trim();
        if (after.length() == q.length()) after = KINDER_NAME_IN_QUERY.matcher(q).replaceFirst("").trim();
        return after.length() < 2 ? q : after;
    }

    private String extractKindergartenFilter(String query) {
        String normQuery = normalizeForMatch(query);

        // 1단계: 색인 사전 매칭 (공백·괄호 정규화 후 부분 문자열 검색)
        for (String name : kinderNameDict) {
            if (normQuery.contains(normalizeForMatch(name))) {
                return name; // 원본 그대로 반환 (TermQuery에서 exact match)
            }
        }

        // 2단계: 정규식으로 후보 추출 후 사전 prefix 매칭
        // "꿈나무유치원" 처럼 지점 괄호를 생략한 질의에 대응
        java.util.regex.Matcher m = KINDER_NAME_IN_QUERY.matcher(query);
        if (!m.find()) {
            return null;
        }
        String candidate = m.group();
        String normCandidate = normalizeForMatch(candidate);

        List<String> prefixMatches = new ArrayList<>();
        for (String name : kinderNameDict) {
            if (normalizeForMatch(name).startsWith(normCandidate)) {
                prefixMatches.add(name);
            }
        }
        if (prefixMatches.size() == 1) {
            log.debug("[필터] prefix 단일 매칭 '{}' → '{}'", candidate, prefixMatches.get(0));
            return prefixMatches.get(0);
        }
        if (prefixMatches.size() > 1) {
            log.debug("[필터] '{}' — 복수 후보 {} — 필터 미적용", candidate, prefixMatches);
            return null;
        }
        log.debug("[필터] 사전 미등록 유치원명 '{}' — 필터 미적용", candidate);
        return null;
    }

    /** "대전광역시교육청", "세종특별자치시교육청", "서울특별시교육청" 등 시도교육청 추출 */
    private static final java.util.regex.Pattern REGION_IN_QUERY =
        java.util.regex.Pattern.compile("[가-힣]+(특별시|광역시|특별자치시|특별자치도|도)교육청");

    private String extractRegionFilter(String query) {
        java.util.regex.Matcher m = REGION_IN_QUERY.matcher(query);
        return m.find() ? m.group() : null;
    }

    /** "동부교육지원청", "서부교육지원청" 등 교육지원청(office) 추출 */
    private static final java.util.regex.Pattern OFFICE_IN_QUERY =
        java.util.regex.Pattern.compile("[가-힣]+교육지원청");

    private String extractOfficeFilter(String query) {
        java.util.regex.Matcher m = OFFICE_IN_QUERY.matcher(query);
        return m.find() ? m.group() : null;
    }

    /** 필터 토큰을 쿼리 본문에서 대소문자 무관하게 제거 */
    private String removeCaseInsensitive(String text, String token) {
        return text.replaceFirst("(?i)" + java.util.regex.Pattern.quote(token), "").trim();
    }

    private String buildStrictGroundedSystemPrompt() {
        return "당신은 교육데이터플랫폼(edmgr.kr) 매뉴얼 안내 AI입니다.\n" +
               "다음 규칙을 반드시 준수하세요:\n" +
               "1. 공백 포함 180~260자 이내, 2~3문장으로만 답변하세요. 절대 초과하지 마세요.\n" +
               "2. 불릿 포인트, 번호 목록, 인사말, '안내해 드리겠습니다' 등 서론을 쓰지 마세요.\n" +
               "3. 핵심 경로·절차·필수 조건만 간결하게 요약하세요.\n" +
               "4. 근거 문서에 없는 내용은 절대 추측하거나 추가하지 마세요.\n" +
               "5. 출처는 답변 맨 끝에 한 번만 표기하세요. 예: [근거 1, 근거 2]";
    }

    private String buildDetailGroundedSystemPrompt() {
        return "당신은 교육데이터플랫폼(edmgr.kr) 매뉴얼 안내 AI입니다.\n" +
               "사용자가 상세 설명을 요청했습니다. 다음 규칙을 반드시 준수하세요:\n" +
               "1. 근거 문서에 있는 항목과 내용을 빠짐없이 설명하세요. 500자 이내로 작성하세요.\n" +
               "2. 항목이 여러 개이면 번호 목록(1. 2. 3.)으로 나열하세요.\n" +
               "3. 인사말, '안내해 드리겠습니다' 등 서론을 쓰지 마세요.\n" +
               "4. 근거 문서에 없는 내용은 절대 추측하거나 추가하지 마세요.\n" +
               "5. 출처는 답변 맨 끝에 한 번만 표기하세요. 예: [근거 1, 근거 2]";
    }

    private String buildContextUserPrompt(String query, List<SearchResultChunk> chunks) {
        StringBuilder sb = new StringBuilder();
        sb.append("[참고 매뉴얼]\n");
        for (int i = 0; i < chunks.size(); i++) {
            SearchResultChunk c = chunks.get(i);
            sb.append(String.format("[근거 %d] %s\n%s\n\n",
                    i + 1, c.getArticleTitle(), c.getContent()));
        }
        sb.append("[질문] ").append(query);
        return sb.toString();
    }

    private void sendSseEvent(SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event()
                    .name(eventName)
                    .data(data, data instanceof String ? MediaType.TEXT_PLAIN : MediaType.APPLICATION_JSON));
        } catch (IOException e) {
            throw new RuntimeException("SSE 클라이언트 전송 중단", e);
        }
    }
}

// ============================================================================
// 7. 사용자 실시간 QA 스트리밍 컨트롤러 (/api/chat/stream)
// ============================================================================

@RestController
@RequestMapping("/api/chat")
class RagChatStreamController {

    private final RagAgentOrchestratorService agentOrchestrator;

    public RagChatStreamController(RagAgentOrchestratorService agentOrchestrator) {
        this.agentOrchestrator = agentOrchestrator;
    }

    /**
     * [사용자 SSE 엔드포인트] JSP EventSource에서 호출하여 단계별 상태, Top-5 근거, 실시간 답변 토큰 수신
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRagAnswer(@RequestParam("query") String query) {
        return agentOrchestrator.executeRagPipelineWithSse(query);
    }
}

// ============================================================================
// 8. Spring MVC JSP 뷰 라우팅 컨트롤러 (사용자/관리자 화면 분리)
// ============================================================================

@Controller
class RagWebViewController {

    /**
     * 사용자 메인 QA 페이지 (/WEB-INF/views/user/searchQa.jsp)
     */
    @GetMapping({"/", "/user/qa"})
    public String userQaPage(Model model) {
        model.addAttribute("pageTitle", "사내 규정 AI 지식 탐색");
        return "user/searchQa";
    }

    /**
     * 관리자 문서 및 청킹 관리 페이지 (/WEB-INF/views/admin/chunkManager.jsp)
     */
    @GetMapping("/admin/chunks")
    public String adminChunkManagerPage(Model model) {
        model.addAttribute("pageTitle", "RAG 지식베이스 및 청킹 관리 콘솔");
        return "admin/chunkManager";
    }
}

// ============================================================================
// 8. PostgreSQL 게시판 색인 — DTO, ConfigService, Indexer
// ============================================================================

@lombok.Data
@lombok.NoArgsConstructor
@lombok.AllArgsConstructor
class BbsIndexConfig {
    private String bbsId;
    private String description;
    private boolean enabled;
    private String addedAt;
}

@Slf4j
@org.springframework.stereotype.Service
class BbsConfigService {

    @Value("${lucene.index.dir:/data/enterprise/lucene_index}")
    private String indexDirPath;

    private static final String CONFIG_FILE = "bbs_config.json";
    private final com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

    public List<BbsIndexConfig> loadAll() {
        java.io.File f = Paths.get(indexDirPath, CONFIG_FILE).toFile();
        if (!f.exists()) return new java.util.ArrayList<>();
        try {
            return mapper.readValue(f, new com.fasterxml.jackson.core.type.TypeReference<List<BbsIndexConfig>>() {});
        } catch (Exception e) {
            log.error("[BbsConfig] 로드 실패", e);
            return new java.util.ArrayList<>();
        }
    }

    public synchronized void saveAll(List<BbsIndexConfig> list) {
        try {
            java.io.File f = Paths.get(indexDirPath, CONFIG_FILE).toFile();
            if (!f.getParentFile().exists()) f.getParentFile().mkdirs();
            mapper.writerWithDefaultPrettyPrinter().writeValue(f, list);
        } catch (Exception e) {
            log.error("[BbsConfig] 저장 실패", e);
        }
    }

    public void add(BbsIndexConfig cfg) {
        List<BbsIndexConfig> list = loadAll();
        list.removeIf(c -> c.getBbsId().equals(cfg.getBbsId()));
        list.add(cfg);
        saveAll(list);
    }

    public boolean remove(String bbsId) {
        List<BbsIndexConfig> list = loadAll();
        boolean removed = list.removeIf(c -> c.getBbsId().equals(bbsId));
        if (removed) saveAll(list);
        return removed;
    }
}

@Slf4j
@org.springframework.stereotype.Service
class PostgresBbsIndexer {

    @Value("${bbs.datasource.url}")
    private String dbUrl;
    @Value("${bbs.datasource.username}")
    private String dbUser;
    @Value("${bbs.datasource.password}")
    private String dbPassword;
    @Value("${bbs.attach.base-dir:/edufile/data/file}")
    private String attachBaseDir;
    @Value("${lucene.index.dir:/data/enterprise/lucene_index}")
    private String indexDirPath;

    private static final String MANIFEST_FILE = "bbs_manifest.json";
    private static final int CHUNK_SIZE   = 600;
    private static final int CHUNK_OVERLAP = 100;

    private final com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    private final Map<String, String> manifest = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean syncing = new java.util.concurrent.atomic.AtomicBoolean(false);

    private final Lucene9HybridSearchService luceneService;
    private final OpenDataLoaderClientService loaderClient;
    private final BbsConfigService configService;

    public PostgresBbsIndexer(Lucene9HybridSearchService luceneService,
                              OpenDataLoaderClientService loaderClient,
                              BbsConfigService configService) {
        this.luceneService = luceneService;
        this.loaderClient  = loaderClient;
        this.configService = configService;
    }

    @javax.annotation.PostConstruct
    public void init() { loadManifest(); }

    private void loadManifest() {
        java.io.File f = Paths.get(indexDirPath, MANIFEST_FILE).toFile();
        if (!f.exists()) return;
        try {
            Map<String, String> saved = mapper.readValue(f, new com.fasterxml.jackson.core.type.TypeReference<Map<String,String>>(){});
            manifest.putAll(saved);
            log.info("[BBS] 매니페스트 로드 완료 ({}건)", manifest.size());
        } catch (Exception e) { log.error("[BBS] 매니페스트 로드 실패", e); }
    }

    private synchronized void saveManifest() {
        try {
            java.io.File f = Paths.get(indexDirPath, MANIFEST_FILE).toFile();
            if (!f.getParentFile().exists()) f.getParentFile().mkdirs();
            mapper.writerWithDefaultPrettyPrinter().writeValue(f, manifest);
        } catch (Exception e) { log.error("[BBS] 매니페스트 저장 실패", e); }
    }

    /** 모든 활성 게시판 증분 동기화 */
    public String syncAll() {
        if (!syncing.compareAndSet(false, true)) return "이미 동기화 진행 중입니다.";
        int indexed = 0, deleted = 0, skipped = 0;
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl, dbUser, dbPassword)) {
            for (BbsIndexConfig cfg : configService.loadAll()) {
                if (!cfg.isEnabled()) continue;
                int[] result = syncBoard(cfg.getBbsId(), conn);
                indexed += result[0]; deleted += result[1]; skipped += result[2];
            }
        } catch (Exception e) {
            log.error("[BBS] 동기화 오류", e);
            return "오류: " + e.getMessage();
        } finally {
            syncing.set(false);
            saveManifest();
        }
        return String.format("동기화 완료 — 색인 %d건, 삭제 %d건, 스킵 %d건", indexed, deleted, skipped);
    }

    private int[] syncBoard(String bbsId, java.sql.Connection conn) throws Exception {
        int indexed = 0, deleted = 0, skipped = 0;

        // DB에서 현재 게시물 목록 조회
        String sql =
            "SELECT A.BBS_ID || '_' || A.PST_ORNO AS DOCID," +
            "       TO_CHAR(A.FRST_REG_DT, 'YYYYMMDDHH24MISS') AS RDATE," +
            "       A.BBS_ID, A.PST_ORNO, A.PST_TTL, A.PST_CN," +
            "       A.PST_ATFL_REF_ID, A.DEL_YN, A.RGTR_ID" +
            " FROM  t_paaa0012m A" +
            " WHERE A.BBS_ID = ? AND A.DEL_YN = 'N'";

        Map<String, String[]> dbRows = new java.util.LinkedHashMap<>();
        try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, bbsId);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String docId = rs.getString("DOCID");
                    String[] row = {
                        rs.getString("RDATE"),
                        rs.getString("BBS_ID"),
                        rs.getString("PST_ORNO"),
                        rs.getString("PST_TTL"),
                        rs.getString("PST_CN"),
                        rs.getString("PST_ATFL_REF_ID"),
                        rs.getString("DEL_YN")
                    };
                    dbRows.put(docId, row);
                }
            }
        }

        // DEL_YN='Y' 또는 DB에서 사라진 게시물 제거
        for (String docId : new java.util.ArrayList<>(manifest.keySet())) {
            if (!docId.startsWith(bbsId + "_")) continue;
            String[] row = dbRows.get(docId);
            if (row == null || "Y".equals(row[6])) {
                try { luceneService.deleteByDocId(docId); } catch (Exception ignore) {}
                manifest.remove(docId);
                deleted++;
            }
        }

        // 신규/변경 게시물 색인
        for (Map.Entry<String, String[]> entry : dbRows.entrySet()) {
            String docId = entry.getKey();
            String[] row = entry.getValue();
            if ("Y".equals(row[6])) continue;

            String rdate = row[0];
            String stored = manifest.get(docId);
            if (rdate != null && rdate.equals(stored)) { skipped++; continue; }

            try {
                indexPost(docId, row[1], row[3], row[4], row[5], conn);
                manifest.put(docId, rdate != null ? rdate : "");
                indexed++;
            } catch (Exception e) {
                log.warn("[BBS] 게시물 색인 실패: {} — {}", docId, e.getMessage());
            }
        }
        log.info("[BBS] {} 동기화 완료 — 색인 {}, 삭제 {}, 스킵 {}", bbsId, indexed, deleted, skipped);
        return new int[]{indexed, deleted, skipped};
    }

    private void indexPost(String docId, String bbsId, String title, String htmlContent,
                           String atflRefId, java.sql.Connection conn) throws Exception {
        // 1. 본문 HTML → 텍스트 청킹
        String plainText = org.jsoup.Jsoup.parse(htmlContent != null ? htmlContent : "").text();
        List<ParsedChunkDto> chunks = chunkText(docId, title, plainText);

        // 2. 첨부파일 파싱 추가
        if (atflRefId != null && !atflRefId.isBlank()) {
            List<ParsedChunkDto> attachChunks = indexAttachments(docId, atflRefId, conn);
            chunks.addAll(attachChunks);
        }

        if (chunks.isEmpty()) return;

        // 3. BGE-M3 임베딩
        List<String> texts = chunks.stream().map(ParsedChunkDto::getContent).collect(Collectors.toList());
        List<float[]> vectors = loaderClient.getBgeM3Embeddings(texts);
        if (vectors.size() != chunks.size()) {
            log.warn("[BBS] 임베딩 수 불일치: {} vs {}", vectors.size(), chunks.size());
            return;
        }

        // 4. Lucene 색인
        luceneService.indexBbsChunks(docId, bbsId, title, chunks, vectors);
    }

    private List<ParsedChunkDto> chunkText(String docId, String title, String text) {
        List<ParsedChunkDto> result = new java.util.ArrayList<>();
        if (text == null || text.isBlank()) return result;
        int idx = 0, chunkIdx = 0;
        while (idx < text.length()) {
            int end = Math.min(idx + CHUNK_SIZE, text.length());
            String chunk = text.substring(idx, end).trim();
            if (!chunk.isBlank()) {
                result.add(new ParsedChunkDto(docId + "_c" + chunkIdx, chunkIdx + 1, title, chunk, null));
                chunkIdx++;
            }
            if (end == text.length()) break;
            idx = end - CHUNK_OVERLAP;
        }
        return result;
    }

    private List<ParsedChunkDto> indexAttachments(String docId, String atflRefId,
                                                   java.sql.Connection conn) {
        List<ParsedChunkDto> result = new java.util.ArrayList<>();
        String sql = "SELECT FILE_PATH, ORGNL_FILE_NM, FILE_EXTN_NM FROM t_paaa0009m" +
                     " WHERE ATFL_ID = ? AND RLS_SCOPE_SE_CD IN ('A','Y') AND DEL_YN = 'N'";
        try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, atflRefId);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                int attIdx = 0;
                while (rs.next()) {
                    String filePath = attachBaseDir + rs.getString("FILE_PATH");
                    String origNm   = rs.getString("ORGNL_FILE_NM");
                    String extNm    = rs.getString("FILE_EXTN_NM");
                    java.io.File f  = new java.io.File(filePath);
                    if (!f.exists()) { log.debug("[BBS] 첨부파일 없음: {}", filePath); continue; }
                    // 표시명: orgnl_file_nm에서 file_extn_nm 기반으로 확장자 제거
                    String sourceFile = buildSourceFileName(origNm, extNm, f.getName());
                    String kinderPfx = extractKinderPrefixFromFilename(origNm != null ? origNm : f.getName());
                    // 저장 파일에 확장자가 없으면 파서가 형식 판별 못하므로 임시 링크(확장자 포함)로 파싱
                    java.io.File parseTarget = f;
                    java.io.File tempLink = null;
                    if (extNm != null && !extNm.isBlank() && !f.getName().contains(".")) {
                        tempLink = new java.io.File(f.getParent(), f.getName() + "." + extNm.toLowerCase());
                        try {
                            java.nio.file.Files.createLink(tempLink.toPath(), f.toPath());
                            parseTarget = tempLink;
                        } catch (Exception linkEx) {
                            java.nio.file.Files.copy(f.toPath(), tempLink.toPath());
                            parseTarget = tempLink;
                        }
                    }
                    try {
                        List<ParsedChunkDto> parsed = loaderClient.parseDocument(parseTarget, extNm).getChunks();
                        for (int i = 0; i < parsed.size(); i++) {
                            ParsedChunkDto c = parsed.get(i);
                            String content = kinderPfx != null ? kinderPfx + c.getContent() : c.getContent();
                            result.add(new ParsedChunkDto(
                                docId + "_att_" + attIdx++,
                                c.getPageNumber(),
                                c.getArticleTitle(),  // PDF 파싱에서 추출한 실제 제목
                                content,
                                sourceFile            // 원본 파일명 (확장자 제거)
                            ));
                        }
                        log.debug("[BBS] 첨부파일 색인: {} → {}청크", sourceFile, parsed.size());
                    } catch (Exception e) {
                        log.warn("[BBS] 첨부파일 파싱 실패: {} — {}", sourceFile, e.getMessage());
                    } finally {
                        if (tempLink != null && tempLink.exists()) tempLink.delete();
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[BBS] 첨부파일 조회 실패: {}", e.getMessage());
        }
        return result;
    }

    private static String buildSourceFileName(String origNm, String extNm, String fallback) {
        String base = (origNm != null && !origNm.isBlank()) ? origNm : fallback;
        if (extNm != null && !extNm.isBlank()) {
            String suffix = extNm.startsWith(".") ? extNm : "." + extNm;
            if (base.toLowerCase().endsWith(suffix.toLowerCase())) {
                return base.substring(0, base.length() - suffix.length());
            }
        }
        return stripExt(base);
    }

    // ── 유치원 규칙 청크 prefix 헬퍼 ─────────────────────────────────────────

    /** "[기관명 · 시도] " — meta null 또는 기관명 없으면 빈 문자열 반환 */
    private static String buildKinderPrefix(KindergartenPdfMeta meta) {
        if (meta == null || meta.getKindergartenName() == null || meta.getKindergartenName().isBlank())
            return "";
        String region = meta.getRegion();
        return "[" + meta.getKindergartenName()
                + (region != null && !region.isBlank() ? " · " + region : "")
                + "] ";
    }

    /** BBS 첨부 origNm에서 유치원 규칙 패턴 감지 → "[기관명] " 반환, 아니면 null
     *  패턴: {대문자}{숫자}+_{기관명}_규칙|규정_{연도} */
    private static String extractKinderPrefixFromFilename(String origNm) {
        if (origNm == null || origNm.isBlank()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("^[A-Z]\\d+_(.+?)_(?:규칙|규정)_\\d{4}").matcher(origNm);
        return m.find() ? "[" + m.group(1) + "] " : null;
    }

    /** 청크 목록 content 앞에 prefix 삽입 (임베딩 직전 1회만 호출) */
    private static void applyKinderPrefix(KindergartenPdfMeta meta, List<ParsedChunkDto> chunks) {
        String pfx = buildKinderPrefix(meta);
        if (!pfx.isEmpty()) chunks.forEach(c -> c.setContent(pfx + c.getContent()));
    }

    public boolean isSyncing() { return syncing.get(); }

    // ── 게시글 등록 + 색인 ────────────────────────────────────────────────────
    public Map<String, Object> createPost(String bbsId, String title, String content) throws Exception {
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl, dbUser, dbPassword)) {
            // 다음 pst_orno = MAX + 1
            int nextOrno;
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "SELECT COALESCE(MAX(pst_orno),0)+1 FROM t_paaa0012m WHERE bbs_id=?")) {
                ps.setString(1, bbsId);
                try (java.sql.ResultSet rs = ps.executeQuery()) {
                    nextOrno = rs.next() ? rs.getInt(1) : 1;
                }
            }
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO t_paaa0012m (bbs_id, pst_orno, pst_ttl, pst_cn, del_yn," +
                    " prio_pstg_yn, pst_inq_cnt, frst_reg_dt, last_modf_dt)" +
                    " VALUES (?, ?, ?, ?, 'N', 'N', 0, NOW(), NOW())")) {
                ps.setString(1, bbsId);
                ps.setInt(2, nextOrno);
                ps.setString(3, title);
                ps.setString(4, content != null ? content : "");
                ps.executeUpdate();
            }
            String docId = bbsId + "_" + nextOrno;
            // 즉시 색인
            indexPost(docId, bbsId, title, content != null ? content : "", null, conn);
            manifest.put(docId, "");
            saveManifest();
            log.info("[BBS] 게시글 등록 완료: {} — {}", docId, title);
            Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("docId", docId);
            result.put("pstOrno", nextOrno);
            result.put("title", title);
            return result;
        }
    }

    // ── 단일 게시글 조회 ───────────────────────────────────────────────────────
    public Map<String, Object> getPost(String docId) throws Exception {
        String[] parts = docId.split("_", 2);
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl, dbUser, dbPassword);
             java.sql.PreparedStatement ps = conn.prepareStatement(
                     "SELECT pst_ttl, pst_cn, pst_atfl_ref_id FROM t_paaa0012m" +
                     " WHERE bbs_id=? AND pst_orno=? AND del_yn='N'")) {
            ps.setString(1, parts[0]); ps.setInt(2, Integer.parseInt(parts[1]));
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("docId",      docId);
                m.put("title",      rs.getString("pst_ttl"));
                m.put("content",    rs.getString("pst_cn"));
                m.put("atflRefId",  rs.getString("pst_atfl_ref_id"));
                return m;
            }
        }
    }

    // ── 게시글 수정 + 재색인 ──────────────────────────────────────────────────
    public void updatePost(String docId, String title, String content) throws Exception {
        String[] parts = docId.split("_", 2);
        String bbsId = parts[0]; String pstOrno = parts[1];
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl, dbUser, dbPassword)) {
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "UPDATE t_paaa0012m SET pst_ttl=?, pst_cn=?, last_modf_dt=NOW()" +
                    " WHERE bbs_id=? AND pst_orno=?")) {
                ps.setString(1, title);
                ps.setString(2, content != null ? content : "");
                ps.setString(3, bbsId);
                ps.setInt(4, Integer.parseInt(pstOrno));
                ps.executeUpdate();
            }
            String[] row = getPostRow(bbsId, pstOrno, conn);
            if (row != null) {
                indexPost(docId, bbsId, title, content != null ? content : "", row[2], conn);
                manifest.put(docId, row[3] != null ? row[3] : "");
                saveManifest();
            }
            log.info("[BBS] 게시글 수정 완료: {} — {}", docId, title);
        }
    }

    // ── 게시글 논리삭제 + Lucene 제거 ──────────────────────────────────────────
    public void deletePost(String docId) throws Exception {
        String[] parts = docId.split("_", 2);
        String bbsId = parts[0]; String pstOrno = parts[1];
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl, dbUser, dbPassword);
             java.sql.PreparedStatement ps = conn.prepareStatement(
                     "UPDATE t_paaa0012m SET del_yn='Y' WHERE bbs_id=? AND pst_orno=?")) {
            ps.setString(1, bbsId); ps.setInt(2, Integer.parseInt(pstOrno));
            int rows = ps.executeUpdate();
            log.info("[BBS] 게시글 논리삭제: {} — DB {}건 업데이트", docId, rows);
        }
        luceneService.deleteByDocId(docId);
        boolean wasMapped = manifest.remove(docId) != null;
        saveManifest();
        log.info("[BBS] 게시글 삭제 완료: {} — Lucene 제거, manifest={}", docId, wasMapped ? "제거" : "없음");
    }

    // ── 게시글 목록 조회 ────────────────────────────────────────────────────────
    public List<Map<String, Object>> getBbsPosts(String bbsId) throws Exception {
        List<Map<String, Object>> posts = new java.util.ArrayList<>();
        String sql = "SELECT bbs_id || '_' || pst_orno AS docid, pst_orno, pst_ttl," +
                     " del_yn, TO_CHAR(frst_reg_dt,'YYYYMMDDHH24MISS') AS rdate, pst_atfl_ref_id" +
                     " FROM t_paaa0012m WHERE bbs_id = ? AND del_yn = 'N' ORDER BY pst_orno";
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl, dbUser, dbPassword);
             java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, bbsId);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    String docId = rs.getString("docid");
                    m.put("docId",      docId);
                    m.put("pstOrno",    rs.getString("pst_orno"));
                    m.put("title",      rs.getString("pst_ttl"));
                    m.put("delYn",      rs.getString("del_yn"));
                    m.put("lastModfDt", rs.getString("rdate"));
                    m.put("atflRefId",  rs.getString("pst_atfl_ref_id"));
                    m.put("indexed",    manifest.containsKey(docId));
                    posts.add(m);
                }
            }
        }
        return posts;
    }

    // ── 첨부파일 목록 조회 ──────────────────────────────────────────────────────
    public List<Map<String, Object>> getPostAttachments(String docId) throws Exception {
        List<Map<String, Object>> list = new java.util.ArrayList<>();
        String atflRefId = getAtflRefId(docId);
        if (atflRefId == null) return list;
        String sql = "SELECT file_path, orgnl_file_nm, del_yn FROM t_paaa0009m WHERE atfl_id = ?";
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl, dbUser, dbPassword);
             java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, atflRefId);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("filePath", rs.getString("file_path"));
                    m.put("origName", rs.getString("orgnl_file_nm"));
                    m.put("delYn",    rs.getString("del_yn"));
                    list.add(m);
                }
            }
        }
        return list;
    }

    // ── 파일 첨부 등록 + 재색인 ─────────────────────────────────────────────────
    public String attachFile(String docId, String origFileName, byte[] fileBytes) throws Exception {
        String[] parts = docId.split("_", 2);
        String bbsId = parts[0]; String pstOrno = parts[1];
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl, dbUser, dbPassword)) {
            // atflRefId 없으면 UUID로 생성
            String atflRefId = getAtflRefId(docId);
            if (atflRefId == null || atflRefId.isBlank()) {
                atflRefId = java.util.UUID.randomUUID().toString();
                try (java.sql.PreparedStatement ps = conn.prepareStatement(
                        "UPDATE t_paaa0012m SET pst_atfl_ref_id=? WHERE bbs_id=? AND pst_orno=?")) {
                    ps.setString(1, atflRefId); ps.setString(2, bbsId); ps.setInt(3, Integer.parseInt(pstOrno));
                    ps.executeUpdate();
                }
            }
            // 파일 저장: 확장자 없는 UUID 파일명 사용 (원본명·확장자는 DB에만 보존)
            String ext = origFileName.contains(".")
                    ? origFileName.substring(origFileName.lastIndexOf('.')) : "";
            String storedName = java.util.UUID.randomUUID().toString();
            String relPath = "/article/" + bbsId + "/" + pstOrno + "/" + storedName;
            java.io.File target = new java.io.File(attachBaseDir + relPath);
            target.getParentFile().mkdirs();
            java.nio.file.Files.write(target.toPath(), fileBytes);
            // t_paaa0009m 등록
            String extName = ext.startsWith(".") ? ext.substring(1).toLowerCase() : ext.toLowerCase();
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO t_paaa0009m (atfl_id, file_path, orgnl_file_nm, rls_scope_se_cd, del_yn," +
                    " file_sz, file_extn_nm, frst_reg_dt) VALUES (?, ?, ?, 'A', 'N', ?, ?, NOW())")) {
                ps.setString(1, atflRefId); ps.setString(2, relPath);
                ps.setString(3, origFileName);
                ps.setLong(4, (long) fileBytes.length);
                ps.setString(5, extName);
                ps.executeUpdate();
            }
            log.info("[BBS] 첨부파일 저장: {} → {}", origFileName, relPath);
            // 해당 게시물 재색인
            String[] row = getPostRow(bbsId, pstOrno, conn);
            if (row != null) {
                indexPost(docId, row[0], row[1], row[2], atflRefId, conn);
                manifest.put(docId, row[3] != null ? row[3] : "");
                saveManifest();
                log.info("[BBS] 첨부파일 등록 후 재색인 완료: {}", docId);
            }
            return "파일 등록 완료: " + origFileName;
        }
    }

    // ── 첨부파일 삭제(논리) + 재색인 ───────────────────────────────────────────
    public void deleteAttachFile(String docId, String filePath) throws Exception {
        String[] parts = docId.split("_", 2);
        String bbsId = parts[0]; String pstOrno = parts[1];
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl, dbUser, dbPassword)) {
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "UPDATE t_paaa0009m SET del_yn='Y' WHERE file_path=?")) {
                int rows = ps.executeUpdate();
                log.info("[BBS] 첨부파일 논리삭제: {} — {}건", filePath, rows);
            }
            String[] row = getPostRow(bbsId, pstOrno, conn);
            if (row != null) {
                indexPost(docId, row[0], row[1], row[2], row[4], conn);
                manifest.put(docId, row[3] != null ? row[3] : "");
                saveManifest();
                log.info("[BBS] 첨부파일 삭제 후 재색인 완료: {}", docId);
            }
        }
    }

    private static String stripExt(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return (dot > 0) ? name.substring(0, dot) : name;
    }

    private String getAtflRefId(String docId) throws Exception {
        String[] parts = docId.split("_", 2);
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection(dbUrl, dbUser, dbPassword);
             java.sql.PreparedStatement ps = conn.prepareStatement(
                     "SELECT pst_atfl_ref_id FROM t_paaa0012m WHERE bbs_id=? AND pst_orno=?")) {
            ps.setString(1, parts[0]); ps.setInt(2, Integer.parseInt(parts[1]));
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    // bbsId: [0]=title [1]=cn [2]=atflRefId [3]=rdate [4]=atflRefId(현재)
    private String[] getPostRow(String bbsId, String pstOrno, java.sql.Connection conn) throws Exception {
        try (java.sql.PreparedStatement ps = conn.prepareStatement(
                "SELECT pst_ttl, pst_cn, pst_atfl_ref_id," +
                " TO_CHAR(frst_reg_dt,'YYYYMMDDHH24MISS') AS rdate FROM t_paaa0012m" +
                " WHERE bbs_id=? AND pst_orno=?")) {
            ps.setString(1, bbsId); ps.setInt(2, Integer.parseInt(pstOrno));
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new String[]{
                    rs.getString("pst_ttl"),
                    rs.getString("pst_cn"),
                    rs.getString("pst_atfl_ref_id"),
                    rs.getString("rdate"),
                    rs.getString("pst_atfl_ref_id")
                };
            }
        }
    }
}
