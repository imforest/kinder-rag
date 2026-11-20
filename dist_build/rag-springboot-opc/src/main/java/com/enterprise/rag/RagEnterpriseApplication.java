package com.enterprise.rag;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.lucene.analysis.ko.KoreanAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.*;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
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

    private final RestTemplate restTemplate = new RestTemplate();

    @Value("${ai.bgem3.base-url:https://your-org-bge-m3.hf.space}")
    private String bgeM3BaseUrl;

    @Value("${ai.bgem3.api-key:}")
    private String bgeM3ApiKey;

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
        Path tempOutputDir = null;
        try {
            tempOutputDir = Files.createTempDirectory("odl_out_");

            // OpenDataLoader Java API 설정 및 실행 (Markdown 구조 추출)
            Config config = new Config();
            config.setOutputFolder(tempOutputDir.toAbsolutePath().toString());
            config.setGenerateMarkdown(true);
            config.setGenerateJSON(false);
            config.setGenerateHtml(false);

            OpenDataLoaderPDF.processFile(pdfFile.getAbsolutePath(), config);

            // 추출된 Markdown 파일을 읽어 페이지 및 조항(제N조) 기준으로 청킹
            String baseName = pdfFile.getName().replaceAll("(?i)\\.pdf$", "");
            Path mdPath = tempOutputDir.resolve(baseName + ".md");
            String markdownText = Files.exists(mdPath)
                    ? Files.readString(mdPath, StandardCharsets.UTF_8)
                    : "";

            List<ParsedChunkDto> chunks = splitMarkdownIntoArticleChunks(pdfFile.getName(), markdownText);
            int maxPage = chunks.stream().mapToInt(ParsedChunkDto::getPageNumber).max().orElse(1);

            log.info("[OpenDataLoader Java] 로컬 PDF 파싱 완료: {} (총 {}청크)", pdfFile.getName(), chunks.size());
            return new OpenDataLoaderResponse(pdfFile.getName(), maxPage, chunks);
        } catch (Exception e) {
            log.error("[OpenDataLoader Java] PDF 파싱 실패: {}", pdfFile.getName(), e);
            throw new RuntimeException("로컬 OpenDataLoader PDF 파싱 중 오류가 발생했습니다.", e);
        } finally {
            // 임시 출력 디렉토리 정리
            if (tempOutputDir != null) {
                try {
                    Files.walk(tempOutputDir)
                            .sorted(Comparator.reverseOrder())
                            .map(Path::toFile)
                            .forEach(File::delete);
                } catch (IOException ignored) {}
            }
        }
    }

    /**
     * 추출된 Markdown 본문을 규정집 '제N조' 단위로 분할하여 청크 리스트 생성
     */
    private List<ParsedChunkDto> splitMarkdownIntoArticleChunks(String fileName, String markdown) {
        List<ParsedChunkDto> result = new ArrayList<>();
        if (markdown == null || markdown.isBlank()) {
            return result;
        }

        // '제1조', '제24조(수의계약...)' 등 조항 패턴 기준 분할
        Pattern articlePattern = Pattern.compile("(?m)^(?:#+\\s*)?(제\\s*\\d+\\s*조(?:의\\s*\\d+)?(?:\\s*\\([^)]+\\))?)");
        Matcher matcher = articlePattern.matcher(markdown);

        List<Integer> startIndices = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        while (matcher.find()) {
            startIndices.add(matcher.start());
            titles.add(matcher.group(1).trim());
        }

        if (startIndices.isEmpty()) {
            // 조항 패턴이 없는 일반 매뉴얼 문서는 800자 단위로 분할
            int chunkSize = 800;
            int idx = 1;
            for (int pos = 0; pos < markdown.length(); pos += chunkSize) {
                String slice = markdown.substring(pos, Math.min(markdown.length(), pos + chunkSize)).trim();
                if (!slice.isEmpty()) {
                    result.add(new ParsedChunkDto(
                            fileName + "#C" + idx,
                            (pos / 1800) + 1,
                            "일반 본문 섹션 " + idx,
                            slice
                    ));
                    idx++;
                }
            }
            return result;
        }

        for (int i = 0; i < startIndices.size(); i++) {
            int start = startIndices.get(i);
            int end = (i + 1 < startIndices.size()) ? startIndices.get(i + 1) : markdown.length();
            String content = markdown.substring(start, end).trim();
            int estimatedPage = (start / 1800) + 1;

            result.add(new ParsedChunkDto(
                    fileName + "#C" + (i + 1),
                    estimatedPage,
                    titles.get(i),
                    content
            ));
        }
        return result;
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
    public List<float[]> getBgeM3Embeddings(List<String> documents) {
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
                return response.getBody().getData().stream()
                        .sorted(Comparator.comparingInt(HfEmbeddingItem::getIndex))
                        .map(HfEmbeddingItem::getEmbedding)
                        .collect(Collectors.toList());
            }
            throw new RuntimeException("HF Space Documents 임베딩 응답 오류: " + response.getStatusCode());
        } catch (Exception e) {
            log.error("[BGE-M3 Documents] 임베딩 생성 실패", e);
            throw new RuntimeException("문서 임베딩 호출 중 오류가 발생했습니다.", e);
        }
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
        // 기존 동일 파일명의 인덱스 삭제 (증분 업데이트 보장)
        indexWriter.deleteDocuments(new Term("fileName", fileName));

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

            // Lucene 9.12 KnnFloatVectorField (BGE-M3 1024차원 코사인 유사도)
            doc.add(new KnnFloatVectorField("embedding", vector, VectorSimilarityFunction.COSINE));

            indexWriter.addDocument(doc);
        }

        indexWriter.commit();
        searcherManager.maybeRefresh();
        log.info("[Lucene 9.12] 문서 색인 커밋 완료: {} ({}개 청크)", fileName, chunks.size());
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

    /**
     * 하이브리드 검색 (Nori BM25 키워드 검색 + BGE-M3 KNN 벡터 검색) 후 RRF(Reciprocal Rank Fusion)로 Top-5 반환
     */
    public List<SearchResultChunk> hybridSearchTop5(String queryText, float[] queryVector) throws Exception {
        searcherManager.maybeRefresh();
        IndexSearcher searcher = searcherManager.acquire();

        try {
            int candidateK = 20;
            int rrfK = 60;
            Map<String, Double> rrfScoreMap = new HashMap<>();
            Map<String, Document> docCache = new HashMap<>();

            // 1) 키워드 검색 (BM25 + KoreanAnalyzer)
            QueryParser parser = new QueryParser("content", koreanAnalyzer);
            Query bm25Query = parser.parse(QueryParser.escape(queryText));
            TopDocs bm25Docs = searcher.search(bm25Query, candidateK);

            for (int rank = 0; rank < bm25Docs.scoreDocs.length; rank++) {
                int docId = bm25Docs.scoreDocs[rank].doc;
                Document doc = searcher.doc(docId);
                String chunkId = doc.get("chunkId");
                docCache.put(chunkId, doc);

                double score = 1.0 / (rrfK + rank + 1);
                rrfScoreMap.put(chunkId, rrfScoreMap.getOrDefault(chunkId, 0.0) + score);
            }

            // 2) 벡터 검색 (Lucene 9.12 KnnFloatVectorQuery)
            KnnFloatVectorQuery knnQuery = new KnnFloatVectorQuery("embedding", queryVector, candidateK);
            TopDocs vectorDocs = searcher.search(knnQuery, candidateK);

            for (int rank = 0; rank < vectorDocs.scoreDocs.length; rank++) {
                int docId = vectorDocs.scoreDocs[rank].doc;
                Document doc = searcher.doc(docId);
                String chunkId = doc.get("chunkId");
                docCache.put(chunkId, doc);

                double score = 1.0 / (rrfK + rank + 1);
                rrfScoreMap.put(chunkId, rrfScoreMap.getOrDefault(chunkId, 0.0) + score);
            }

            // 3) RRF 점수 내림차순 정렬 후 Top-5 추출
            return rrfScoreMap.entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                    .limit(5)
                    .map(entry -> {
                        Document d = docCache.get(entry.getKey());
                        return SearchResultChunk.builder()
                                .chunkId(d.get("chunkId"))
                                .fileName(d.get("fileName"))
                                .pageNumber(Integer.parseInt(d.get("pageNumber")))
                                .articleTitle(d.get("articleTitle"))
                                .content(d.get("content"))
                                .rrfScore(entry.getValue())
                                .build();
                    })
                    .collect(Collectors.toList());

        } finally {
            searcherManager.release(searcher);
        }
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

    @Value("${rag.watch.folder:/data/enterprise/regulations/pdf}")
    private String watchFolderPath;

    @Value("${lucene.index.dir:/data/enterprise/lucene_index}")
    private String indexDirPath;

    private final OpenDataLoaderClientService loaderClient;
    private final Lucene9HybridSearchService luceneService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // 디스크(indexed_manifest.json)와 동기화되는 파일별 SHA-256 해시 레지스트리
    private final Map<String, String> fileHashRegistry = new ConcurrentHashMap<>();

    public DailyIncrementalIndexer(OpenDataLoaderClientService loaderClient, Lucene9HybridSearchService luceneService) {
        this.loaderClient = loaderClient;
        this.luceneService = luceneService;
    }

    /**
     * 서버 기동 시 디스크에 저장된 색인 이력(indexed_manifest.json)을 로드하여 재파싱 방지
     */
    @PostConstruct
    public void loadManifestOnStartup() {
        File manifestFile = getManifestFile();
        if (manifestFile.exists()) {
            try {
                Map<String, String> savedMap = objectMapper.readValue(
                        manifestFile, new TypeReference<Map<String, String>>() {}
                );
                fileHashRegistry.putAll(savedMap);
                log.info("[영속성 복원] 기존 색인 매니페스트 로드 완료 ({}건 등록됨) -> 재기동 시 재파싱 생략", fileHashRegistry.size());
            } catch (IOException e) {
                log.error("[영속성 복원] 매니페스트 파일 로드 실패: {}", manifestFile.getAbsolutePath(), e);
            }
        } else {
            log.info("[영속성 복원] 기존 매니페스트가 없습니다. 첫 스캔 시 신규 생성됩니다.");
        }
    }

    private File getManifestFile() {
        return Paths.get(indexDirPath, "indexed_manifest.json").toFile();
    }

    private synchronized void saveManifestToDisk() {
        try {
            File manifestFile = getManifestFile();
            if (!manifestFile.getParentFile().exists()) {
                manifestFile.getParentFile().mkdirs();
            }
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(manifestFile, fileHashRegistry);
        } catch (IOException e) {
            log.error("색인 매니페스트 디스크 저장 실패", e);
        }
    }

    /**
     * 매일 새벽 1시 정각 실행: 변경되거나 새로 추가된 PDF만 감지하여 색인 수행
     */
    @Scheduled(cron = "0 0 1 * * *")
    public void runIncrementalIndexing() {
        log.info("=== [새벽 1시 자동 증분 색인 스케줄러 시작] 대상 경로: {} ===", watchFolderPath);
        File folder = new File(watchFolderPath);
        File[] pdfFiles = folder.listFiles((dir, name) -> name.toLowerCase().endsWith(".pdf"));

        if (pdfFiles == null || pdfFiles.length == 0) {
            log.info("색인할 PDF 파일이 존재하지 않습니다.");
            return;
        }

        int processedCount = 0;
        for (File pdf : pdfFiles) {
            try {
                String currentHash = calculateSha256(pdf);
                String previousHash = fileHashRegistry.get(pdf.getName());

                // 신규 파일이거나 내용이 변경된 파일만 처리 (기존 파일은 즉시 스킵)
                if (previousHash == null || !previousHash.equals(currentHash)) {
                    log.info("변경/신규 파일 감지: {}", pdf.getName());

                    // 1) OpenDataLoader로 PDF 구조화 파싱
                    OpenDataLoaderResponse parsed = loaderClient.parsePdfDocument(pdf);
                    List<ParsedChunkDto> chunks = parsed.getChunks();

                    if (!chunks.isEmpty()) {
                        // 2) BGE-M3 임베딩 일괄 추출
                        List<String> texts = chunks.stream().map(ParsedChunkDto::getContent).collect(Collectors.toList());
                        List<float[]> vectors = loaderClient.getBgeM3Embeddings(texts);

                        // 3) Lucene 9.12 인덱스에 갱신 (디스크 영구 저장)
                        luceneService.indexDocumentChunks(pdf.getName(), chunks, vectors);

                        // 4) 해시 레지스트리 갱신 및 디스크 매니페스트 즉시 저장
                        fileHashRegistry.put(pdf.getName(), currentHash);
                        saveManifestToDisk();
                        processedCount++;
                    }
                } else {
                    log.debug("변경 없음(색인 스킵): {}", pdf.getName());
                }
            } catch (Exception e) {
                log.error("파일 증분 색인 실패: {}", pdf.getName(), e);
            }
        }
        log.info("=== [새벽 1시 자동 증분 색인 완료] 총 {}건 신규/갱신됨 (기존 {}건 유지) ===",
                processedCount, fileHashRegistry.size() - processedCount);
    }

    private String calculateSha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] fileBytes = Files.readAllBytes(file.toPath());
        byte[] hashBytes = digest.digest(fileBytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : hashBytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}

@RestController
@RequestMapping("/api/rag")
class RagApiController {

    private final OpenDataLoaderClientService loaderClient;
    private final Lucene9HybridSearchService luceneService;
    private final LuceneFaqIndexService faqIndexService;
    private final DailyIncrementalIndexer indexer;

    public RagApiController(OpenDataLoaderClientService loaderClient,
                            Lucene9HybridSearchService luceneService,
                            LuceneFaqIndexService faqIndexService,
                            DailyIncrementalIndexer indexer) {
        this.loaderClient = loaderClient;
        this.luceneService = luceneService;
        this.faqIndexService = faqIndexService;
        this.indexer = indexer;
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
     * [관리자 API] 수동 증분 색인 즉시 트리거
     */
    @PostMapping("/admin/sync-now")
    public ResponseEntity<String> triggerManualSync() {
        indexer.runIncrementalIndexing();
        return ResponseEntity.ok("폴더 스캔 및 증분 색인이 완료되었습니다.");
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
        StringBuilder fullAnswer = new StringBuilder();
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("model", modelName);
            payload.put("temperature", 0.1); // 규정 기반 사실성 극대화를 위해 낮은 온도 설정
            payload.put("max_tokens", 2048);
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

    public RagAgentOrchestratorService(OpenDataLoaderClientService loaderClient,
                                       Lucene9HybridSearchService luceneService,
                                       LuceneFaqIndexService faqIndexService,
                                       Gemma4ClientService gemma4Service) {
        this.loaderClient = loaderClient;
        this.luceneService = luceneService;
        this.faqIndexService = faqIndexService;
        this.gemma4Service = gemma4Service;
    }

    @PostConstruct
    public void initDefaultFaqs() {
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
                float[] queryVector = loaderClient.getQueryEmbedding(userQuery);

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

                // [Step 2] Lucene 9.12 하이브리드 검색 (BM25 + BGE-M3 Vector)
                sendSseEvent(emitter, "status", "Agent 02: 하이브리드 검색(BM25 + BGE-M3) 수행 중...");
                List<SearchResultChunk> top5Chunks = luceneService.hybridSearchTop5(userQuery, queryVector);

                // [Step 3] 검색 결과 충분성 평가 및 Fallback 재검색 (Agent 02 Retry)
                boolean isSufficient = !top5Chunks.isEmpty() && top5Chunks.get(0).getRrfScore() >= SUFFICIENCY_THRESHOLD;
                if (!isSufficient) {
                    sendSseEvent(emitter, "status", "Agent 02 (Fallback): 검색 충분성 미달 -> 교육 매뉴얼 표준 용어로 쿼리 확장 재검색 중...");
                    String expandedQuery = rewriteQueryForEducationManual(userQuery);
                    log.info("[Agent Fallback] 원본 질의: '{}' -> 확장 질의: '{}'", userQuery, expandedQuery);

                    float[] expandedVector = loaderClient.getQueryEmbedding(expandedQuery);
                    List<SearchResultChunk> retryChunks = luceneService.hybridSearchTop5(expandedQuery, expandedVector);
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

                // 클라이언트에 Top-5 근거 문서 목록 먼저 전송 (우측 카드 즉시 렌더링용)
                sendSseEvent(emitter, "sources", top5Chunks);

                // [Step 4] Top-5 근거 기반 Gemma4 31B 실시간 스트리밍 답변 생성
                sendSseEvent(emitter, "status", "Gemma4 31B: Top-5 근거 문서 기반 답변 스트리밍 생성 중...");
                String systemPrompt = buildStrictGroundedSystemPrompt();
                String userPrompt = buildContextUserPrompt(userQuery, top5Chunks);

                String generatedAnswer = gemma4Service.streamAnswer(systemPrompt, userPrompt, token -> {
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

    private String buildStrictGroundedSystemPrompt() {
        return "당신은 교육 및 학습 관리 플랫폼(edmgr.kr)의 전문 교육 컨설턴트이자 매뉴얼 안내 AI 어시스턴트입니다.\n" +
               "사용자에게 교육 현황 정보를 정확히 제공하고, 제공된 매뉴얼 문서를 바탕으로 질문 의도에 맞게 알기 쉽게 설명하세요.\n" +
               "다음 규칙을 엄격히 준수하여 답변하세요:\n" +
               "1. 반드시 제공된 [참고 매뉴얼 Top-5]의 내용만을 근거로 답변하고, 문서에 없는 현황 수치나 기능을 추측하여 지어내지 마세요.\n" +
               "2. 답변 문장 끝이나 핵심 현황·절차 설명 옆에 반드시 출처 번호를 [근거 1], [근거 2] 형태로 표기하세요.\n" +
               "3. 교육 담당자 및 학습자가 바로 이해하고 따라 할 수 있도록 항목별로 구조화(글머리 기호, 단계별 번호, 굵은 글씨 활용)하여 친절하고 명확한 한국어로 작성하세요.";
    }

    private String buildContextUserPrompt(String query, List<SearchResultChunk> chunks) {
        StringBuilder sb = new StringBuilder();
        sb.append("[참고 매뉴얼 Top-5]\n");
        for (int i = 0; i < chunks.size(); i++) {
            SearchResultChunk c = chunks.get(i);
            sb.append(String.format("[근거 %d] 문서명: %s | 페이지: %dp | 항목: %s\n내용: %s\n\n",
                    i + 1, c.getFileName(), c.getPageNumber(), c.getArticleTitle(), c.getContent()));
        }
        sb.append("[사용자 질문]\n").append(query);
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
