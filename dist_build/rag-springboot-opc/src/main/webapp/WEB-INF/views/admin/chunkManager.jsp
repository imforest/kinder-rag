<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8"%>
<%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>

<!DOCTYPE html>
<html lang="ko">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>K-RAG Admin</title>

    <!-- CSS 포함 (Spring Boot static 기준) -->
    <link rel="stylesheet" href="<c:url value='/css/rag-style.css'/>">
</head>
<body>

<header class="navbar">
    <div class="nav-inner">
        <div class="brand-box">
            <div class="brand-logo admin">A</div>
            <span class="brand-title">K-RAG Admin <span class="brand-sub admin">Lucene 9.12 &amp; BGE-M3 청킹 관리 콘솔</span></span>
        </div>
        <div class="nav-actions">
            <button onclick="triggerManualSync()" class="btn-sync">폴더 즉시 증분 색인</button>
            <a href="<c:url value='/user/qa'/>" class="nav-link">&larr; 사용자 QA 화면</a>
        </div>
    </div>
</header>

<main class="container">
    <div class="admin-grid">
        <section class="panel-card">
            <div class="card-header">
                <h2 class="card-title">색인 완료 문서 목록 (PDF)</h2>
                <span class="card-meta" id="docTotalBadge">로딩 중...</span>
            </div>
            <table class="doc-table">
                <thead>
                    <tr>
                        <th>문서 파일명</th>
                        <th style="width: 90px; text-align: right;">청크 수</th>
                    </tr>
                </thead>
                <tbody id="docTableBody">
                    <tr><td colspan="2" style="text-align:center; color:#94A3B8; padding:24px;">문서 목록을 불러오는 중...</td></tr>
                </tbody>
            </table>

            <div class="guide-box">
                <strong style="display:block; margin-bottom:4px; color:#0F172A;">관리자 청킹 튜닝 가이드</strong>
                PDF 표나 다단 레이아웃 파싱 과정에서 문장이 부자연스럽게 잘린 경우, 우측 에디터에서 텍스트를 보정한 뒤 <b>[저장 및 BGE-M3 재임베딩]</b>을 누르면 벡터와 Lucene 인덱스가 즉시 갱신됩니다.
            </div>
        </section>

        <section class="panel-card">
            <div class="card-header">
                <div>
                    <h2 class="card-title" id="selectedDocTitle">문서를 선택하세요</h2>
                    <span class="card-meta">조항 및 섹션별 원문 청크 에디터</span>
                </div>
            </div>
            <div id="chunkEditorList" class="chunk-list">
                <div class="empty-box">좌측 목록에서 PDF 문서를 클릭하면 분할된 청크 원문이 표시됩니다.</div>
            </div>
        </section>
    </div>
</main>

<div id="toastBox" class="toast hidden"></div>

<script>
    let loadedChunks = [];

    function showToast(msg) {
        const box = document.getElementById('toastBox');
        box.textContent = msg;
        box.classList.remove('hidden');
        setTimeout(() => box.classList.add('hidden'), 3200);
    }

    async function loadDocuments() {
        try {
            const res = await fetch('<c:url value="/api/rag/admin/documents"/>');
            const docs = await res.json();
            const tbody = document.getElementById('docTableBody');
            document.getElementById('docTotalBadge').textContent = '총 ' + docs.length + '개 문서';

            if (!docs || docs.length === 0) {
                tbody.innerHTML = '<tr><td colspan="2" style="text-align:center; color:#94A3B8; padding:24px;">색인된 문서가 없습니다.</td></tr>';
                return;
            }

            tbody.innerHTML = docs.map((d, idx) => `
                <tr id="doc-row-\${idx}" onclick="selectDocument(\${idx}, '\${d.fileName.replace(/'/g, "\\'")}')">
                    <td>\${d.fileName}</td>
                    <td style="text-align:right;"><span class="badge-count">\${d.chunkCount}개</span></td>
                </tr>
            `).join('');

            selectDocument(0, docs[0].fileName);
        } catch (e) {
            showToast('문서 목록 조회 실패: ' + e.message);
        }
    }

    async function selectDocument(rowIdx, fileName) {
        document.querySelectorAll('#docTableBody tr').forEach(tr => tr.classList.remove('active'));
        const activeRow = document.getElementById('doc-row-' + rowIdx);
        if (activeRow) activeRow.classList.add('active');

        document.getElementById('selectedDocTitle').textContent = fileName;
        const listEl = document.getElementById('chunkEditorList');
        listEl.innerHTML = '<div class="empty-box">청크 데이터를 불러오는 중...</div>';

        try {
            const res = await fetch('<c:url value="/api/rag/admin/chunks"/>?fileName=' + encodeURIComponent(fileName));
            loadedChunks = await res.json();

            listEl.innerHTML = loadedChunks.map((c, i) => `
                <div class="chunk-item">
                    <div class="chunk-meta">
                        <span class="chunk-id-tag">\${c.chunkId} · p.\${c.pageNumber}</span>
                        <span style="font-size:12px; font-weight:700; color:#2563EB;">\${c.articleTitle || '일반 섹션'}</span>
                    </div>
                    <textarea id="chunk-text-\${i}" rows="4" class="chunk-textarea">\${c.content}</textarea>
                    <div class="chunk-footer">
                        <button onclick="saveSingleChunk(\${i})" class="btn-save">저장 및 BGE-M3 재임베딩</button>
                    </div>
                </div>
            `).join('');
        } catch (e) {
            listEl.innerHTML = '<div class="empty-box" style="color:#DC2626;">청크 조회 오류: ' + e.message + '</div>';
        }
    }

    async function saveSingleChunk(idx) {
        const chunk = loadedChunks[idx];
        const updatedText = document.getElementById('chunk-text-' + idx).value.trim();
        if (!updatedText) return;

        const payload = Object.assign({}, chunk, { content: updatedText });
        try {
            showToast('BGE-M3 재임베딩 및 Lucene 인덱스 갱신 중...');
            const res = await fetch('<c:url value="/api/rag/admin/chunk"/>', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
            const msg = await res.text();
            loadedChunks[idx].content = updatedText;
            showToast(msg);
        } catch (e) {
            showToast('저장 실패: ' + e.message);
        }
    }

    async function triggerManualSync() {
        try {
            showToast('PDF 폴더 스캔 및 증분 색인을 시작합니다...');
            const res = await fetch('<c:url value="/api/rag/admin/sync-now"/>', { method: 'POST' });
            const msg = await res.text();
            showToast(msg);
            loadDocuments();
        } catch (e) {
            showToast('동기화 오류: ' + e.message);
        }
    }

    window.addEventListener('DOMContentLoaded', loadDocuments);
</script>

</body>
</html>
