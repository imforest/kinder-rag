import time
from typing import List, Optional, Union
from fastapi import FastAPI, HTTPException
from pydantic import BaseModel
from FlagEmbedding import BGEM3FlagModel

app = FastAPI(
    title="Enterprise BGE-M3 Embedding Inference Server",
    description="Spring Boot RAG 연계를 위한 Hugging Face Space BGE-M3 임베딩 API",
    version="1.0.0"
)

# BGE-M3 모델 로드 (HF Space CPU/GPU 환경 자동 대응)
model = BGEM3FlagModel("BAAI/bge-m3", use_fp16=True)

# 간단한 인메모리 성능 메트릭 저장소
metrics_state = {
    "start_time": time.time(),
    "total_requests": 0,
    "query_requests": 0,
    "document_requests": 0,
    "total_texts_embedded": 0,
    "total_latency_ms": 0.0
}

# ============================================================================
# 요청 / 응답 스키마 정의
# ============================================================================

class UnifiedEmbeddingRequest(BaseModel):
    input: Union[str, List[str]]
    input_type: Optional[str] = "document"  # "query" 또는 "document"
    model: Optional[str] = "BAAI/bge-m3"

class QueryEmbeddingRequest(BaseModel):
    query: str

class DocumentEmbeddingRequest(BaseModel):
    documents: List[str]

class EmbeddingDataItem(BaseModel):
    index: int
    embedding: List[float]

class EmbeddingApiResponse(BaseModel):
    model: str = "BAAI/bge-m3"
    dimension: int = 1024
    data: List[EmbeddingDataItem]
    elapsed_ms: float

# ============================================================================
# 핵심 임베딩 헬퍼 함수
# ============================================================================

def encode_texts(texts: List[str], req_type: str) -> EmbeddingApiResponse:
    if not texts:
        raise HTTPException(status_code=400, detail="임베딩할 텍스트가 비어 있습니다.")

    start = time.time()
    # BGE-M3 Dense Vector(1024차원) 추출
    output = model.encode(
        texts,
        batch_size=32,
        max_length=8192,
        return_dense=True,
        return_sparse=False,
        return_colbert_vecs=False
    )
    dense_vecs = output["dense_vecs"]
    elapsed_ms = round((time.time() - start) * 1000, 2)

    # 메트릭 업데이트
    metrics_state["total_requests"] += 1
    metrics_state["total_texts_embedded"] += len(texts)
    metrics_state["total_latency_ms"] += elapsed_ms
    if req_type == "query":
        metrics_state["query_requests"] += 1
    else:
        metrics_state["document_requests"] += 1

    data_items = [
        EmbeddingDataItem(index=i, embedding=vec.tolist())
        for i, vec in enumerate(dense_vecs)
    ]

    return EmbeddingApiResponse(
        dimension=len(data_items[0].embedding) if data_items else 1024,
        data=data_items,
        elapsed_ms=elapsed_ms
    )

# ============================================================================
# API 엔드포인트 명세 구현
# ============================================================================

@app.post("/v1/embeddings", response_model=EmbeddingApiResponse)
def create_embeddings(req: UnifiedEmbeddingRequest):
    """통합 임베딩 API (단건 문자열 또는 문자열 리스트 처리)"""
    texts = [req.input] if isinstance(req.input, str) else req.input
    return encode_texts(texts, req.input_type or "document")

@app.post("/v1/embeddings/query", response_model=EmbeddingApiResponse)
def create_query_embedding(req: QueryEmbeddingRequest):
    """사용자 질의(Query) 전용 임베딩 API"""
    return encode_texts([req.query], "query")

@app.post("/v1/embeddings/documents", response_model=EmbeddingApiResponse)
def create_documents_embedding(req: DocumentEmbeddingRequest):
    """문서 청크(Documents) 배치 임베딩 API"""
    return encode_texts(req.documents, "document")

@app.get("/health")
def health_check():
    """서비스 상태 헬스체크"""
    return {
        "status": "UP",
        "model": "BAAI/bge-m3",
        "dimension": 1024
    }

@app.get("/metrics")
def get_metrics():
    """성능 지표 및 요청 통계 반환"""
    total_req = metrics_state["total_requests"]
    avg_latency = round(metrics_state["total_latency_ms"] / total_req, 2) if total_req > 0 else 0.0
    return {
        "uptime_seconds": round(time.time() - metrics_state["start_time"], 1),
        "total_requests": total_req,
        "query_requests": metrics_state["query_requests"],
        "document_requests": metrics_state["document_requests"],
        "total_texts_embedded": metrics_state["total_texts_embedded"],
        "avg_latency_ms": avg_latency
    }
