"""
RAGAS 평가 스크립트 — 유치원규칙 + 교육데이터플랫폼 골든셋
사용법:
    pip install ragas datasets langchain-community langchain-openai
    export HF_API_KEY=hf_...
    python eval_ragas.py [--golden GOLDEN_SET_PATH] [--output REPORT_DIR]
"""

import argparse
import json
import os
import time
import csv
from pathlib import Path

import requests

RAG_EVAL_URL   = "http://localhost:8080/api/rag/admin/eval"
GOLDEN_SET_DIR = "/home/opc/data/edmgr/golden_set"
OUTPUT_DIR     = "/home/opc/data/edmgr/eval_reports"


# ============================================================================
# 1. Spring Boot RAG eval 엔드포인트 호출
# ============================================================================

def call_rag_eval(question: str, timeout: int = 120) -> dict:
    resp = requests.post(RAG_EVAL_URL, json={"query": question}, timeout=timeout)
    resp.raise_for_status()
    return resp.json()


# ============================================================================
# 2. 간이 메트릭 (LLM 호출 불필요)
# ============================================================================

def context_recall_simple(standard_answer: str, contexts: list) -> float:
    """표준 답변 키워드가 검색 컨텍스트에 포함되는 비율"""
    if not contexts:
        return 0.0
    answer_tokens = set(standard_answer.replace(" ", ""))
    all_ctx = "".join(c["content"] for c in contexts)
    matched = sum(1 for t in answer_tokens if t in all_ctx)
    return round(matched / max(len(answer_tokens), 1), 4)


def reference_hit(reference_doc: str, contexts: list) -> bool:
    """참조 조문이 검색 articleTitle에 포함되는지"""
    if not reference_doc:
        return False
    ref_key = reference_doc.split(">")[-1].strip()
    return any(ref_key in c.get("articleTitle", "") for c in contexts)


# ============================================================================
# 3. RAGAS LLM-based 평가
#    Spring Boot eval 호출은 위 루프에서 질문당 1회만 수행.
#    RAGAS는 수집된 응답으로 LLM judge를 별도 호출 (Spring Boot 재호출 없음).
# ============================================================================

BGE_M3_SPACE_URL = "https://imforest-keris-bgem3.hf.space"


class BgeM3SpaceEmbeddings:
    """BGE-M3 HF Space 커스텀 임베딩 (LangChain Embeddings 호환)"""

    def embed_documents(self, texts: list) -> list:
        resp = requests.post(
            f"{BGE_M3_SPACE_URL}/v1/embeddings/documents",
            json={"documents": texts},
            timeout=120,
        )
        resp.raise_for_status()
        data = resp.json()["data"]
        return [item["embedding"] for item in sorted(data, key=lambda x: x["index"])]

    def embed_query(self, text: str) -> list:
        resp = requests.post(
            f"{BGE_M3_SPACE_URL}/v1/embeddings/query",
            json={"query": text},
            timeout=30,
        )
        resp.raise_for_status()
        return resp.json()["data"][0]["embedding"]


def run_llm_evaluation(dataset_rows: list) -> dict | None:
    try:
        from ragas import evaluate
        from ragas.metrics import faithfulness, answer_relevancy, context_recall, context_precision
        from datasets import Dataset
        from langchain_community.chat_models import ChatOpenAI

        hf_key = os.environ.get("HF_API_KEY", "")
        if not hf_key:
            print("  [SKIP] HF_API_KEY 환경변수 미설정 — export HF_API_KEY=hf_...")
            return None

        print("  [RAGAS] 평가 시작 (faithfulness / answer_relevancy / context_recall / context_precision)...")
        llm_judge = ChatOpenAI(
            model="google/gemma-4-31B-it",
            openai_api_base="https://router.huggingface.co/v1",
            openai_api_key=hf_key,
            temperature=0,
        )
        embeddings = BgeM3SpaceEmbeddings()
        ds = Dataset.from_dict({
            "question":    [r["question"]       for r in dataset_rows],
            "answer":      [r["generatedAnswer"] for r in dataset_rows],
            "contexts":    [[c["content"] for c in r["contexts"]] for r in dataset_rows],
            "ground_truth":[r["standardAnswer"]  for r in dataset_rows],
        })
        result = evaluate(
            ds,
            metrics=[faithfulness, answer_relevancy, context_recall, context_precision],
            llm=llm_judge,
            embeddings=embeddings,
        )
        return result.to_pandas().select_dtypes(include="number").mean().to_dict()
    except ImportError:
        print("  [SKIP] ragas 미설치 — pip install ragas datasets langchain-community")
        return None
    except Exception as e:
        import traceback
        print(f"  [WARN] RAGAS 오류: {e}")
        traceback.print_exc()
        return None


# ============================================================================
# 4. 메인 평가 루프
# ============================================================================

def evaluate_golden_set(golden_path: str, output_csv: str):
    with open(golden_path, encoding="utf-8") as f:
        golden = json.load(f)

    print(f"\n=== 골든셋 평가: {Path(golden_path).name} ({len(golden)}개 질문) ===")

    rows = []
    for i, item in enumerate(golden):
        qid  = item.get("faqId", item.get("id", f"Q{i+1}"))
        q    = item["question"]
        std  = item.get("standardAnswer", item.get("answer", ""))
        ref  = item.get("referenceDoc", "")
        diff = item.get("difficulty", item.get("category", "-"))

        print(f"  [{i+1:2d}/{len(golden)}] {qid}: {q[:45]}...")
        t0 = time.time()
        try:
            result   = call_rag_eval(q)
            elapsed  = round(time.time() - t0, 2)
            answer   = result.get("answer", "")
            contexts = result.get("contexts", [])

            ctx_recall = context_recall_simple(std, contexts)
            ref_hit    = reference_hit(ref, contexts)

            rows.append({
                "faqId": qid, "difficulty": diff,
                "question": q, "standardAnswer": std,
                "generatedAnswer": answer, "referenceDoc": ref,
                "refHit": ref_hit, "contextRecall": ctx_recall,
                "retrievedCount": result.get("retrievedCount", 0),
                "elapsedSec": elapsed,
                "contexts": contexts,
            })
            print(f"       ctx_recall={ctx_recall:.2f}  ref_hit={ref_hit}  ({elapsed}s)")
        except Exception as e:
            print(f"       ERROR: {e}")
            rows.append({
                "faqId": qid, "difficulty": diff,
                "question": q, "standardAnswer": std,
                "generatedAnswer": "", "referenceDoc": ref,
                "refHit": False, "contextRecall": 0.0,
                "retrievedCount": 0, "elapsedSec": -1, "contexts": [],
            })

    # LLM-based 평가 (질문당 1회 호출)
    ragas_scores = run_llm_evaluation(rows)

    # CSV 저장 (RAGAS 점수 포함)
    Path(output_csv).parent.mkdir(parents=True, exist_ok=True)
    fields = ["faqId","difficulty","question","standardAnswer","generatedAnswer",
              "referenceDoc","refHit","contextRecall","retrievedCount","elapsedSec"]
    if ragas_scores:
        for k in ragas_scores:
            if isinstance(ragas_scores[k], float):
                fields.append(k)

    csv_rows = []
    for r in rows:
        row = {f: r.get(f, "") for f in fields if f in r}
        if ragas_scores:
            row.update({k: ragas_scores[k] for k in ragas_scores if isinstance(ragas_scores[k], float)})
        csv_rows.append(row)

    with open(output_csv, "w", newline="", encoding="utf-8-sig") as f:
        writer = csv.DictWriter(f, fieldnames=fields, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(csv_rows)

    # 요약
    n      = len(rows)
    avg_cr = sum(r["contextRecall"] for r in rows) / n
    hits   = sum(1 for r in rows if r["refHit"])
    print(f"\n--- 요약 ---")
    print(f"  질문 수        : {n}")
    print(f"  Context Recall : {avg_cr:.4f}  (keyword overlap)")
    print(f"  Ref Hit Rate   : {hits}/{n} = {hits/n:.1%}")
    if ragas_scores:
        print(f"\n  [RAGAS LLM 메트릭]")
        for k, v in ragas_scores.items():
            if isinstance(v, float):
                print(f"    {k}: {v:.4f}")
    print(f"\n  CSV 저장: {output_csv}")


# ============================================================================
# 5. 엔트리포인트
# ============================================================================

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="K-RAG RAGAS 평가 도구")
    parser.add_argument("--golden", default=None,
                        help="골든셋 JSON (기본: 두 파일 모두 실행)")
    parser.add_argument("--output", default=OUTPUT_DIR,
                        help="CSV 리포트 저장 디렉터리")
    args = parser.parse_args()

    ts = time.strftime("%Y%m%d_%H%M%S")
    files = ([args.golden] if args.golden else [
        f"{GOLDEN_SET_DIR}/유치원규칙_골든셋.json",
        f"{GOLDEN_SET_DIR}/교육데이터플랫폼_사용자매뉴얼_골든셋.json",
    ])

    for gf in files:
        if not Path(gf).exists():
            print(f"[SKIP] 파일 없음: {gf}")
            continue
        out = f"{args.output}/{Path(gf).stem}_{ts}.csv"
        evaluate_golden_set(gf, out)
