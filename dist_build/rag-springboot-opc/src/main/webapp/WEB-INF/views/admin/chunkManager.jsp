<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8"%>
<%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>

<!DOCTYPE html>
<html lang="ko">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>K-RAG Admin</title>
    <link rel="stylesheet" href="<c:url value='/css/rag-style.css'/>">
    <style>
        .search-bar { display:flex; gap:6px; margin-bottom:10px; }
        .search-bar input {
            flex:1; padding:6px 10px; border:1px solid #CBD5E1;
            border-radius:6px; font-size:13px; outline:none;
        }
        .search-bar input:focus { border-color:#2563EB; }

        .pagination {
            display:flex; align-items:center; justify-content:flex-end;
            gap:4px; margin-top:10px; font-size:13px;
        }
        .pagination button {
            padding:4px 10px; border:1px solid #CBD5E1; border-radius:5px;
            background:#fff; cursor:pointer; font-size:12px;
        }
        .pagination button:hover:not(:disabled) { background:#EFF6FF; border-color:#2563EB; color:#2563EB; }
        .pagination button:disabled { opacity:.4; cursor:default; }
        .pagination button.active { background:#2563EB; color:#fff; border-color:#2563EB; }
        .pagination .page-info { color:#64748B; padding:0 6px; }

        .tab-row {
            display:flex; border-bottom:2px solid #E2E8F0; margin-bottom:10px;
        }
        .tab-btn {
            padding:6px 16px; border:none; background:none; cursor:pointer;
            font-size:13px; font-weight:600; color:#64748B;
            border-bottom:2px solid transparent; margin-bottom:-2px;
        }
        .tab-btn.active { color:#2563EB; border-bottom-color:#2563EB; }
        .tab-badge {
            display:inline-block; margin-left:5px; padding:1px 6px;
            border-radius:10px; font-size:11px;
            background:#E2E8F0; color:#475569;
        }
        .tab-btn.active .tab-badge { background:#DBEAFE; color:#2563EB; }
        .fail-tab .tab-badge { background:#FEE2E2; color:#DC2626; }

        /* 청크 패널 스크롤 — 바깥 스크롤로 전파 차단 */
        .chunk-list { overscroll-behavior: contain; }
    </style>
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

        <!-- 왼쪽: 문서 목록 -->
        <section class="panel-card">
            <div class="card-header">
                <h2 class="card-title">색인 문서 목록 (PDF)</h2>
                <span class="card-meta" id="docTotalBadge">로딩 중...</span>
            </div>

            <div class="tab-row">
                <button class="tab-btn active" id="tab-ok" onclick="switchTab('ok')">
                    완료 <span class="tab-badge" id="tab-ok-cnt">0</span>
                </button>
                <button class="tab-btn fail-tab" id="tab-fail" onclick="switchTab('fail')">
                    청킹 실패 <span class="tab-badge" id="tab-fail-cnt">0</span>
                </button>
            </div>

            <!-- 완료 탭 -->
            <div id="panel-ok">
                <div class="search-bar">
                    <input type="text" id="docSearchInput" placeholder="파일명 검색..." oninput="onDocSearch()">
                </div>
                <table class="doc-table">
                    <thead><tr><th>문서 파일명</th><th style="width:90px;text-align:right;">청크 수</th></tr></thead>
                    <tbody id="docTableBody">
                        <tr><td colspan="2" style="text-align:center;color:#94A3B8;padding:24px;">문서 목록을 불러오는 중...</td></tr>
                    </tbody>
                </table>
                <div class="pagination" id="docPagination"></div>
            </div>

            <!-- 실패 탭 -->
            <div id="panel-fail" style="display:none;">
                <div class="search-bar">
                    <input type="text" id="failSearchInput" placeholder="파일명 검색..." oninput="onFailSearch()">
                </div>
                <table class="doc-table">
                    <thead><tr><th>문서 파일명</th><th style="width:120px;text-align:right;">실패 사유</th></tr></thead>
                    <tbody id="failTableBody">
                        <tr><td colspan="2" style="text-align:center;color:#94A3B8;padding:24px;">실패한 문서가 없습니다.</td></tr>
                    </tbody>
                </table>
                <div class="pagination" id="failPagination"></div>
            </div>

            <div class="guide-box">
                <strong style="display:block;margin-bottom:4px;color:#0F172A;">관리자 청킹 튜닝 가이드</strong>
                PDF 표나 다단 레이아웃 파싱 과정에서 문장이 부자연스럽게 잘린 경우, 우측 에디터에서 텍스트를 보정한 뒤 <b>[저장 및 BGE-M3 재임베딩]</b>을 누르면 벡터와 Lucene 인덱스가 즉시 갱신됩니다.
            </div>
        </section>

        <!-- 오른쪽: 청크 에디터 -->
        <section class="panel-card">
            <div class="card-header">
                <div>
                    <h2 class="card-title" id="selectedDocTitle">문서를 선택하세요</h2>
                    <span class="card-meta">조항 및 섹션별 원문 청크 에디터</span>
                </div>
                <span class="card-meta" id="chunkTotalBadge"></span>
            </div>

            <div class="search-bar" id="chunkSearchBar" style="display:none;">
                <input type="text" id="chunkSearchInput" placeholder="청크 내용 / 조항명 검색..." oninput="onChunkSearch()">
            </div>

            <div id="chunkEditorList" class="chunk-list">
                <div class="empty-box">좌측 목록에서 PDF 문서를 클릭하면 분할된 청크 원문이 표시됩니다.</div>
            </div>

            <div class="pagination" id="chunkPagination"></div>
        </section>
    </div>
</main>

<div id="toastBox" class="toast hidden"></div>

<script>
    const PAGE_SIZE = 10;

    let allDocs = [], filteredDocs = [], docPage = 0, activeDocRow = -1;
    let loadedChunks = [], filteredChunks = [], chunkPage = 0;
    let allFails = [], filteredFails = [], failPage = 0;

    function showToast(msg) {
        const box = document.getElementById('toastBox');
        box.textContent = msg;
        box.classList.remove('hidden');
        setTimeout(() => box.classList.add('hidden'), 3200);
    }

    function switchTab(tab) {
        document.getElementById('tab-ok').classList.toggle('active',   tab === 'ok');
        document.getElementById('tab-fail').classList.toggle('active', tab === 'fail');
        document.getElementById('panel-ok').style.display   = tab === 'ok'   ? '' : 'none';
        document.getElementById('panel-fail').style.display = tab === 'fail' ? '' : 'none';
    }

    // ── 문서 목록 ──────────────────────────────────────────────
    async function loadDocuments() {
        try {
            const res = await fetch('<c:url value="/api/rag/admin/documents"/>');
            allDocs = await res.json();
            filteredDocs = allDocs;
            docPage = 0;
            document.getElementById('tab-ok-cnt').textContent = allDocs.length;
            document.getElementById('docTotalBadge').textContent = '총 ' + allDocs.length + '개 문서';
            renderDocPage();
            if (allDocs.length > 0) selectDocument(0, allDocs[0].fileName);
        } catch (e) { showToast('문서 목록 조회 실패: ' + e.message); }

        try {
            const r2 = await fetch('<c:url value="/api/rag/admin/failed-documents"/>');
            if (r2.ok) {
                allFails = await r2.json();
                filteredFails = allFails;
                document.getElementById('tab-fail-cnt').textContent = allFails.length;
                renderFailPage();
            }
        } catch (_) {}
    }

    function onDocSearch() {
        const kw = document.getElementById('docSearchInput').value.trim().toLowerCase();
        filteredDocs = kw ? allDocs.filter(d => d.fileName.toLowerCase().includes(kw)) : allDocs;
        docPage = 0;
        renderDocPage();
    }

    function renderDocPage() {
        const slice = filteredDocs.slice(docPage * PAGE_SIZE, (docPage + 1) * PAGE_SIZE);
        const tbody = document.getElementById('docTableBody');
        if (!slice.length) {
            tbody.innerHTML = '<tr><td colspan="2" style="text-align:center;color:#94A3B8;padding:24px;">일치하는 문서가 없습니다.</td></tr>';
            document.getElementById('docPagination').innerHTML = '';
            return;
        }
        tbody.innerHTML = slice.map(d => {
            const idx = allDocs.indexOf(d);
            const cls = idx === activeDocRow ? 'active' : '';
            const name = d.fileName.replace(/'/g, "\\'");
            return '<tr id="doc-row-' + idx + '" class="' + cls + '"'
                 + ' onclick="selectDocument(' + idx + ', \'' + name + '\')">'
                 + '<td>' + d.fileName + '</td>'
                 + '<td style="text-align:right;"><span class="badge-count">' + d.chunkCount + '개</span></td>'
                 + '</tr>';
        }).join('');
        renderPagination('docPagination', docPage,
            Math.ceil(filteredDocs.length / PAGE_SIZE), p => { docPage = p; renderDocPage(); });
    }

    // ── 청크 ───────────────────────────────────────────────────
    async function selectDocument(rowIdx, fileName) {
        activeDocRow = rowIdx;
        document.querySelectorAll('#docTableBody tr').forEach(tr => tr.classList.remove('active'));
        const row = document.getElementById('doc-row-' + rowIdx);
        if (row) row.classList.add('active');

        document.getElementById('selectedDocTitle').textContent = fileName;
        document.getElementById('chunkSearchBar').style.display = '';
        document.getElementById('chunkSearchInput').value = '';
        document.getElementById('chunkEditorList').innerHTML = '<div class="empty-box">청크 데이터를 불러오는 중...</div>';
        document.getElementById('chunkPagination').innerHTML = '';
        document.getElementById('chunkTotalBadge').textContent = '';

        try {
            const res = await fetch('<c:url value="/api/rag/admin/chunks"/>?fileName=' + encodeURIComponent(fileName));
            loadedChunks = await res.json();
            filteredChunks = loadedChunks;
            chunkPage = 0;
            document.getElementById('chunkTotalBadge').textContent = '총 ' + loadedChunks.length + '개 청크';
            renderChunkPage();
        } catch (e) {
            document.getElementById('chunkEditorList').innerHTML =
                '<div class="empty-box" style="color:#DC2626;">청크 조회 오류: ' + e.message + '</div>';
        }
    }

    function onChunkSearch() {
        const kw = document.getElementById('chunkSearchInput').value.trim().toLowerCase();
        filteredChunks = kw
            ? loadedChunks.filter(c =>
                (c.content || '').toLowerCase().includes(kw) ||
                (c.articleTitle || '').toLowerCase().includes(kw))
            : loadedChunks;
        chunkPage = 0;
        renderChunkPage();
    }

    function renderChunkPage() {
        const slice = filteredChunks.slice(chunkPage * PAGE_SIZE, (chunkPage + 1) * PAGE_SIZE);
        const listEl = document.getElementById('chunkEditorList');
        if (!slice.length) {
            listEl.innerHTML = '<div class="empty-box">일치하는 청크가 없습니다.</div>';
            document.getElementById('chunkPagination').innerHTML = '';
            return;
        }
        listEl.innerHTML = slice.map(c => {
            const origIdx = loadedChunks.indexOf(c);
            const title = c.articleTitle || '일반 섹션';
            return '<div class="chunk-item">'
                 + '<div class="chunk-meta">'
                 + '<span class="chunk-id-tag">' + c.chunkId + ' · p.' + c.pageNumber + '</span>'
                 + '<span style="font-size:12px;font-weight:700;color:#2563EB;">' + title + '</span>'
                 + '</div>'
                 + '<textarea id="chunk-text-' + origIdx + '" class="chunk-textarea">' + c.content + '</textarea>'
                 + '<div class="chunk-footer">'
                 + '<button onclick="saveSingleChunk(' + origIdx + ')" class="btn-save">저장 및 BGE-M3 재임베딩</button>'
                 + '</div></div>';
        }).join('');
        renderPagination('chunkPagination', chunkPage,
            Math.ceil(filteredChunks.length / PAGE_SIZE), p => { chunkPage = p; renderChunkPage(); });
        document.getElementById('chunkEditorList').scrollTop = 0;
    }

    // ── 실패 목록 ──────────────────────────────────────────────
    function onFailSearch() {
        const kw = document.getElementById('failSearchInput').value.trim().toLowerCase();
        filteredFails = kw ? allFails.filter(f => f.fileName.toLowerCase().includes(kw)) : allFails;
        failPage = 0;
        renderFailPage();
    }

    function renderFailPage() {
        const slice = filteredFails.slice(failPage * PAGE_SIZE, (failPage + 1) * PAGE_SIZE);
        const tbody = document.getElementById('failTableBody');
        if (!slice.length) {
            tbody.innerHTML = '<tr><td colspan="2" style="text-align:center;color:#94A3B8;padding:24px;">실패한 문서가 없습니다.</td></tr>';
            document.getElementById('failPagination').innerHTML = '';
            return;
        }
        tbody.innerHTML = slice.map(f =>
            '<tr>'
            + '<td>' + f.fileName + '</td>'
            + '<td style="text-align:right;color:#DC2626;font-size:12px;">' + (f.reason || '알 수 없음') + '</td>'
            + '</tr>'
        ).join('');
        renderPagination('failPagination', failPage,
            Math.ceil(filteredFails.length / PAGE_SIZE), p => { failPage = p; renderFailPage(); });
    }

    // ── 페이지네이션 공통 렌더러 ───────────────────────────────
    function renderPagination(id, current, total, onClickFn) {
        const el = document.getElementById(id);
        if (total <= 1) { el.innerHTML = ''; return; }
        const MAX = 5;
        let s = Math.max(0, current - Math.floor(MAX / 2));
        let e = Math.min(total, s + MAX);
        if (e - s < MAX) s = Math.max(0, e - MAX);

        const btn = (label, page, extraClass, disabled) =>
            '<button ' + (disabled ? 'disabled' : '') + ' class="' + extraClass + '"'
            + ' onclick="(' + onClickFn.toString() + ')(' + page + ')">' + label + '</button>';

        let html = btn('&lsaquo;', current - 1, '', current === 0);
        for (let i = s; i < e; i++) html += btn(i + 1, i, i === current ? 'active' : '', false);
        html += btn('&rsaquo;', current + 1, '', current >= total - 1);
        html += '<span class="page-info">' + (current + 1) + ' / ' + total + '</span>';
        el.innerHTML = html;
    }

    // ── 청크 저장 ──────────────────────────────────────────────
    async function saveSingleChunk(origIdx) {
        const chunk = loadedChunks[origIdx];
        const updatedText = document.getElementById('chunk-text-' + origIdx).value.trim();
        if (!updatedText) return;
        try {
            showToast('BGE-M3 재임베딩 및 Lucene 인덱스 갱신 중...');
            const res = await fetch('<c:url value="/api/rag/admin/chunk"/>', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(Object.assign({}, chunk, { content: updatedText }))
            });
            loadedChunks[origIdx].content = updatedText;
            showToast(await res.text());
        } catch (e) { showToast('저장 실패: ' + e.message); }
    }

    // ── 증분 색인 ──────────────────────────────────────────────
    async function triggerManualSync() {
        try {
            showToast('PDF 폴더 스캔 및 증분 색인을 시작합니다...');
            const res = await fetch('<c:url value="/api/rag/admin/sync-now"/>', { method: 'POST' });
            showToast(await res.text());
            loadDocuments();
        } catch (e) { showToast('동기화 오류: ' + e.message); }
    }

    window.addEventListener('DOMContentLoaded', loadDocuments);
</script>

</body>
</html>
