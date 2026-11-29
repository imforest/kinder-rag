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
        .search-bar { display:flex; gap:6px; margin-bottom:8px; }
        .search-bar input {
            flex:1; padding:5px 10px; border:1px solid #CBD5E1;
            border-radius:6px; font-size:13px; outline:none;
        }
        .search-bar input:focus { border-color:#2563EB; }

        .pagination {
            display:flex; align-items:center; justify-content:flex-end;
            gap:4px; margin-top:8px; font-size:13px;
        }
        .pagination button {
            padding:3px 9px; border:1px solid #CBD5E1; border-radius:5px;
            background:#fff; cursor:pointer; font-size:12px;
        }
        .pagination button:hover:not(:disabled) { background:#EFF6FF; border-color:#2563EB; color:#2563EB; }
        .pagination button:disabled { opacity:.4; cursor:default; }
        .pagination button.active { background:#2563EB; color:#fff; border-color:#2563EB; }
        .pagination .page-info { color:#64748B; padding:0 4px; }

        .tab-row { display:flex; border-bottom:2px solid #E2E8F0; margin-bottom:10px; }
        .tab-btn {
            padding:6px 16px; border:none; background:none; cursor:pointer;
            font-size:13px; font-weight:600; color:#64748B;
            border-bottom:2px solid transparent; margin-bottom:-2px;
        }
        .tab-btn.active { color:#2563EB; border-bottom-color:#2563EB; }
        .tab-badge {
            display:inline-block; margin-left:4px; padding:1px 5px;
            border-radius:10px; font-size:11px; background:#E2E8F0; color:#475569;
        }
        .tab-btn.active .tab-badge { background:#DBEAFE; color:#2563EB; }
        .fail-badge { background:#FEE2E2 !important; color:#DC2626 !important; }

        /* 2-탭 메인 탭 */
        .main-tab-row { margin-bottom:0; }
        .main-tab-row .tab-btn { font-size:14px; padding:8px 20px; }

        /* 좌우 분할 패널 */
        .split-panel {
            display:grid;
            grid-template-columns:5fr 7fr;
            gap:0;
            align-items:start;
        }
        .split-left {
            padding:14px 14px 14px 0;
            border-right:1px solid #E2E8F0;
        }
        .split-right {
            padding:14px 0 14px 16px;
        }

        /* 컴팩트 테이블 — 모든 셀 한 줄 */
        .doc-table {
            table-layout:fixed;
            width:100%;
        }
        .doc-table th, .doc-table td {
            white-space:nowrap;
            overflow:hidden;
            text-overflow:ellipsis;
        }
        .col-flex { width:auto; }   /* flexible column — takes remaining space */

        /* 청크 패널 스크롤 */
        .chunk-list { overscroll-behavior:contain; }

        /* ── 테이블 컬럼 너비 (em 기준) ── */

        /* 완료 탭 */
        #panel-ok .doc-table col:nth-child(2){width:7em !important}

        /* 청킹 실패 탭 — 전체 폭 전환 */
        #mpanel-pdf:has(#tab-fail.active){grid-template-columns:minmax(0,1fr)}
        #mpanel-pdf:has(#tab-fail.active) .split-right{display:none}
        #panel-fail .doc-table col:nth-child(1),
        #panel-fail .doc-table col:nth-child(3){width:auto !important}
        #panel-fail .doc-table col:nth-child(2){width:7em !important}
        #panel-fail .doc-table col:nth-child(4){width:13.1em !important}
        #panel-fail .doc-table col:nth-child(5){width:7em !important}
        #panel-fail .doc-table col:nth-child(6){width:7em !important}

        /* 게시판 색인 탭 */
        #mpanel-bbs{grid-template-columns:minmax(0,55fr) minmax(0,45fr)}
        #mpanel-bbs .split-left>.doc-table col:nth-child(1){width:7.7em !important}
        #mpanel-bbs .split-left>.doc-table col:nth-child(2){width:auto !important}
        #mpanel-bbs .split-left>.doc-table col:nth-child(3){width:6.2em !important}
        #mpanel-bbs .split-left>.doc-table col:nth-child(4){width:7.4em !important}
        #mpanel-bbs .split-left>.doc-table col:nth-child(5){width:6.8em !important}

        /* 게시글 목록 */
        #bbsPostPanel .doc-table :is(th,td):nth-child(n+3){padding-left:.5em;padding-right:.5em}
        #bbsPostPanel .doc-table col:nth-child(1){width:4.7em !important}
        #bbsPostPanel .doc-table col:nth-child(2){width:auto !important}
        #bbsPostPanel .doc-table col:nth-child(3){width:2.8em !important}
        #bbsPostPanel .doc-table col:nth-child(4){width:4.7em !important}
        #bbsPostPanel .doc-table col:nth-child(n+5){width:4em !important}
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
    <section class="panel-card" style="padding-bottom:0;">

        <!-- ── 최상위 2-탭 ── -->
        <div class="tab-row main-tab-row">
            <button class="tab-btn active" id="mtab-pdf" onclick="switchMainTab('pdf')">
                색인 문서 (PDF)
                <span class="tab-badge" id="tab-ok-cnt">0</span>
                <span class="tab-badge fail-badge" id="tab-fail-cnt">0</span>
            </button>
            <button class="tab-btn" id="mtab-bbs" onclick="switchMainTab('bbs')">게시판 색인</button>
            <span class="card-meta" id="docTotalBadge" style="margin-left:auto;align-self:center;padding-right:4px;"></span>
        </div>

        <!-- ════════════════════════════════════════════════════
             PDF 탭
        ═════════════════════════════════════════════════════ -->
        <div id="mpanel-pdf" class="split-panel">

            <!-- 왼쪽: 문서 목록 -->
            <div class="split-left">
                <div class="tab-row">
                    <button class="tab-btn active" id="tab-ok"   onclick="switchPdfTab('ok')">완료</button>
                    <button class="tab-btn"         id="tab-fail" onclick="switchPdfTab('fail')">청킹 실패</button>
                </div>

                <!-- 완료 탭 -->
                <div id="panel-ok">
                    <div class="search-bar">
                        <input type="text" id="docSearchInput" placeholder="파일명 검색..." oninput="onDocSearch()">
                    </div>
                    <table id="tbl-docs" class="doc-table">
                        <colgroup><col><col></colgroup>
                        <thead><tr>
                            <th>문서 파일명</th>
                            <th style="text-align:right;">청크 수</th>
                        </tr></thead>
                        <tbody id="docTableBody">
                            <tr><td colspan="2" style="text-align:center;color:#94A3B8;padding:20px;">불러오는 중...</td></tr>
                        </tbody>
                    </table>
                    <div class="pagination" id="docPagination"></div>
                </div>

                <!-- 실패 탭 -->
                <div id="panel-fail" style="display:none;">
                    <div class="search-bar" style="display:flex;gap:8px;align-items:center;">
                        <input type="text" id="failSearchInput" placeholder="파일명 검색..." oninput="onFailSearch()" style="flex:1;">
                        <button onclick="deleteAllMissingFiles()" style="white-space:nowrap;font-size:12px;padding:5px 10px;background:#FEF2F2;color:#DC2626;border:1px solid #FECACA;border-radius:7px;cursor:pointer;">파일 없는 항목 전체 삭제</button>
                    </div>
                    <table id="tbl-fail" class="doc-table">
                        <colgroup><col><col><col><col><col><col></colgroup>
                        <thead><tr>
                            <th>파일명</th>
                            <th style="text-align:center;">구분</th>
                            <th>실패 사유</th>
                            <th>실패 시각</th>
                            <th style="text-align:center;">재시도</th>
                            <th style="text-align:center;">삭제</th>
                        </tr></thead>
                        <tbody id="failTableBody">
                            <tr><td colspan="6" style="text-align:center;color:#94A3B8;padding:20px;">실패한 문서가 없습니다.</td></tr>
                        </tbody>
                    </table>
                    <div class="pagination" id="failPagination"></div>
                </div>

                <div class="guide-box" style="margin-top:12px;">
                    <strong style="display:block;margin-bottom:3px;color:#0F172A;">청킹 튜닝 가이드</strong>
                    우측 에디터에서 청크 텍스트를 보정한 뒤 <b>[저장 및 BGE-M3 재임베딩]</b>을 누르면 벡터와 Lucene 인덱스가 즉시 갱신됩니다.
                </div>
            </div>

            <!-- 오른쪽: 청크 에디터 -->
            <div class="split-right">
                <div class="card-header" style="margin-top:0;">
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
            </div>
        </div>

        <!-- ════════════════════════════════════════════════════
             게시판 색인 탭
        ═════════════════════════════════════════════════════ -->
        <div id="mpanel-bbs" class="split-panel" style="display:none;">

            <!-- 왼쪽: 게시판 관리 -->
            <div class="split-left">
                <div class="card-header" style="margin-top:0;">
                    <h2 class="card-title">게시판 색인 관리</h2>
                    <div style="display:flex;gap:8px;align-items:center;">
                        <span class="card-meta" id="bbsSyncStatus"></span>
                        <button class="btn-sync" onclick="triggerBbsSync()">즉시 동기화</button>
                    </div>
                </div>

                <!-- 등록 폼 -->
                <div style="background:#F8FAFC;border:1px solid #E2E8F0;border-radius:10px;padding:12px;margin-bottom:12px;">
                    <div style="font-size:12px;font-weight:700;color:#475569;margin-bottom:7px;">게시판 색인 대상 추가</div>
                    <div style="display:flex;gap:6px;flex-wrap:wrap;">
                        <input type="text" id="bbsIdInput" placeholder="BBS_ID"
                               style="flex:1;min-width:90px;padding:6px 8px;border:1px solid #CBD5E1;border-radius:6px;font-size:12px;outline:none;">
                        <input type="text" id="bbsDescInput" placeholder="설명"
                               style="flex:2;min-width:100px;padding:6px 8px;border:1px solid #CBD5E1;border-radius:6px;font-size:12px;outline:none;">
                        <label style="display:flex;align-items:center;gap:3px;font-size:12px;cursor:pointer;">
                            <input type="checkbox" id="bbsEnabledInput" checked> 활성
                        </label>
                        <button class="btn-save" style="padding:6px 12px;font-size:12px;" onclick="addBbsConfig()">추가</button>
                    </div>
                </div>

                <!-- 게시판 목록 -->
                <table id="tbl-bbs-cfg" class="doc-table">
                    <colgroup><col><col><col><col><col></colgroup>
                    <thead><tr>
                        <th>BBS_ID</th>
                        <th>설명</th>
                        <th style="text-align:center;">활성</th>
                        <th style="text-align:center;">게시글</th>
                        <th style="text-align:center;">삭제</th>
                    </tr></thead>
                    <tbody id="bbsConfigBody">
                        <tr><td colspan="5" style="text-align:center;color:#94A3B8;padding:16px;">등록된 게시판이 없습니다.</td></tr>
                    </tbody>
                </table>

                <!-- 게시글 목록 (BBS_ID 클릭 시 표시) -->
                <div id="bbsPostPanel" style="display:none;margin-top:12px;">
                    <div style="display:flex;align-items:center;justify-content:space-between;margin-bottom:6px;">
                        <span style="font-size:13px;font-weight:700;" id="bbsPostPanelTitle"></span>
                        <div style="display:flex;gap:5px;">
                            <button onclick="openCreateForm()"
                                    style="font-size:11px;padding:3px 9px;background:#EFF6FF;color:#2563EB;border:1px solid #BFDBFE;border-radius:5px;cursor:pointer;">+ 등록</button>
                            <button onclick="document.getElementById('bbsPostPanel').style.display='none';closePostForm();"
                                    style="font-size:11px;padding:3px 7px;background:#F8FAFC;border:1px solid #CBD5E1;border-radius:5px;cursor:pointer;">닫기</button>
                        </div>
                    </div>

                    <!-- 게시글 등록/수정 폼 -->
                    <div id="bbsPostForm" style="display:none;background:#F8FAFC;border:1px solid #E2E8F0;border-radius:10px;padding:12px;margin-bottom:10px;">
                        <div style="font-size:12px;font-weight:700;color:#334155;margin-bottom:9px;" id="postFormLabel">새 게시글 등록</div>
                        <input type="text" id="newPostTitle" placeholder="제목 *"
                               style="width:100%;box-sizing:border-box;padding:6px 9px;border:1px solid #CBD5E1;border-radius:6px;font-size:13px;outline:none;margin-bottom:7px;">
                        <textarea id="newPostContent" placeholder="내용 (선택)"
                               style="width:100%;box-sizing:border-box;padding:6px 9px;border:1px solid #CBD5E1;border-radius:6px;font-size:13px;outline:none;resize:vertical;min-height:70px;margin-bottom:9px;"></textarea>
                        <div id="postFormAttachList" style="display:none;margin-bottom:9px;">
                            <div style="font-size:11px;font-weight:700;color:#475569;margin-bottom:4px;">기존 첨부파일</div>
                            <div id="postFormAttachItems"></div>
                        </div>
                        <div style="margin-bottom:9px;">
                            <div style="font-size:11px;font-weight:700;color:#475569;margin-bottom:4px;">파일 첨부 (PDF/HWP, 선택)</div>
                            <input type="file" id="newPostFile" accept=".pdf,.hwp,.hwpx"
                                   style="width:100%;box-sizing:border-box;padding:5px 7px;border:1px solid #CBD5E1;border-radius:6px;font-size:12px;">
                        </div>
                        <div style="display:flex;gap:7px;justify-content:flex-end;">
                            <button onclick="closePostForm()"
                                    style="padding:5px 12px;border:1px solid #CBD5E1;border-radius:7px;background:#fff;font-size:13px;cursor:pointer;">취소</button>
                            <button onclick="submitPost()" class="btn-save" style="padding:5px 14px;" id="postFormSubmitBtn">등록 및 색인</button>
                        </div>
                    </div>

                    <div class="search-bar" style="margin-bottom:6px;">
                        <input type="text" id="bbsPostSearchInput" placeholder="제목 검색..." oninput="onBbsPostSearch()">
                    </div>
                    <table id="tbl-bbs-posts" class="doc-table">
                        <colgroup><col><col><col><col><col><col></colgroup>
                        <thead><tr>
                            <th>No.</th>
                            <th>제목</th>
                            <th style="text-align:center;">색인</th>
                            <th style="text-align:center;">청크 확인</th>
                            <th style="text-align:center;">수정</th>
                            <th style="text-align:center;">삭제</th>
                        </tr></thead>
                        <tbody id="bbsPostBody">
                            <tr><td colspan="6" style="text-align:center;color:#94A3B8;padding:14px;">게시글이 없습니다.</td></tr>
                        </tbody>
                    </table>
                </div>

                <div class="guide-box" style="margin-top:12px;">
                    <strong style="display:block;margin-bottom:3px;color:#0F172A;">게시판 증분 색인 안내</strong>
                    BBS_ID 등록 후 <b>[즉시 동기화]</b>로 PostgreSQL 게시글을 Lucene에 색인합니다.
                </div>
            </div>

            <!-- 오른쪽: 청크 뷰어 -->
            <div class="split-right">
                <div class="card-header" style="margin-top:0;">
                    <div>
                        <h2 class="card-title" id="bbsChunkTitle">게시글을 선택하세요</h2>
                        <span class="card-meta">좌측 목록에서 [청크 확인] 클릭</span>
                    </div>
                    <span class="card-meta" id="bbsChunkBadge"></span>
                </div>
                <div id="bbsChunkViewList" class="chunk-list">
                    <div class="empty-box">좌측에서 [청크 확인]을 클릭하면 색인된 청크가 표시됩니다.</div>
                </div>
            </div>
        </div>

    </section>
</main>

<!-- 파일 첨부 모달 (position:fixed — 탭 외부) -->
<div id="bbsAttachModal" style="display:none;position:fixed;inset:0;background:rgba(0,0,0,.4);z-index:100;align-items:center;justify-content:center;">
    <div style="background:#fff;border-radius:16px;padding:24px;width:380px;box-shadow:0 20px 40px rgba(0,0,0,.2);">
        <div style="font-size:15px;font-weight:800;margin-bottom:4px;">파일 첨부</div>
        <div style="font-size:12px;color:#475569;margin-bottom:16px;" id="attachModalDocId"></div>
        <input type="file" id="attachFileInput" accept=".pdf,.hwp,.hwpx"
               style="width:100%;padding:8px;border:1px solid #CBD5E1;border-radius:8px;font-size:13px;margin-bottom:14px;">
        <div style="display:flex;gap:8px;justify-content:flex-end;">
            <button onclick="closeAttachModal()" style="padding:7px 14px;border:1px solid #CBD5E1;border-radius:8px;background:#fff;font-size:13px;cursor:pointer;">취소</button>
            <button onclick="submitAttach()" class="btn-save" style="padding:7px 16px;">등록 및 재색인</button>
        </div>
        <div id="bbsAttachList" style="margin-top:14px;border-top:1px solid #F1F5F9;padding-top:12px;"></div>
    </div>
</div>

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

    // ── 최상위 2-탭 ───────────────────────────────────────────
    function switchMainTab(tab) {
        document.getElementById('mtab-pdf').classList.toggle('active', tab === 'pdf');
        document.getElementById('mtab-bbs').classList.toggle('active', tab === 'bbs');
        document.getElementById('mpanel-pdf').style.display = tab === 'pdf' ? '' : 'none';
        document.getElementById('mpanel-bbs').style.display = tab === 'bbs' ? '' : 'none';
        if (tab === 'bbs') loadBbsConfigs();
    }

    // ── PDF 완료/실패 서브탭 ──────────────────────────────────
    function switchPdfTab(tab) {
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
            tbody.innerHTML = '<tr><td colspan="2" style="text-align:center;color:#94A3B8;padding:20px;">일치하는 문서가 없습니다.</td></tr>';
            document.getElementById('docPagination').innerHTML = '';
            return;
        }
        tbody.innerHTML = slice.map(d => {
            const idx = allDocs.indexOf(d);
            const cls = idx === activeDocRow ? 'active' : '';
            const name = d.fileName.replace(/'/g, "\\'");
            return '<tr id="doc-row-' + idx + '" class="' + cls + '" title="' + d.fileName + '"'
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
            tbody.innerHTML = '<tr><td colspan="6" style="text-align:center;color:#94A3B8;padding:20px;">실패한 문서가 없습니다.</td></tr>';
            document.getElementById('failPagination').innerHTML = '';
            return;
        }
        tbody.innerHTML = slice.map(f => {
            const srcLabel = f.source === 'kinder' ? '유치원' : (f.source === 'manual' ? '일반' : (f.source || ''));
            const srcColor = f.source === 'kinder' ? '#7C3AED' : '#0369A1';
            const safeFileName = (f.fileName || '').replace(/'/g, "\\'");
            const safeKey = (f.registryKey || '').replace(/'/g, "\\'");
            const delBtn = !f.fileExists
                ? '<button onclick="deleteFailedDoc(\'' + safeKey + '\', this)" style="font-size:11px;padding:2px 8px;background:#FEF2F2;color:#DC2626;border:1px solid #FECACA;border-radius:5px;cursor:pointer;">삭제</button>'
                : '<span style="font-size:11px;color:#94A3B8;">파일있음</span>';
            return '<tr>'
                + '<td title="' + (f.fileName||'') + '">' + (f.fileName || '') + '</td>'
                + '<td style="text-align:center;"><span style="font-size:11px;font-weight:700;color:' + srcColor + ';">' + srcLabel + '</span></td>'
                + '<td title="' + (f.reason||'') + '" style="color:#DC2626;font-size:12px;">' + (f.reason || '알 수 없음') + '</td>'
                + '<td style="font-size:11px;color:#94A3B8;">' + (f.failedAt || '') + '</td>'
                + '<td style="text-align:center;"><button onclick="retryIndexFile(\'' + safeFileName + '\', this)" style="font-size:11px;padding:2px 8px;background:#F0FDF4;color:#059669;border:1px solid #BBF7D0;border-radius:5px;cursor:pointer;">재시도</button></td>'
                + '<td style="text-align:center;">' + delBtn + '</td>'
                + '</tr>';
        }).join('');
        renderPagination('failPagination', failPage,
            Math.ceil(filteredFails.length / PAGE_SIZE), p => { failPage = p; renderFailPage(); });
    }

    async function deleteAllMissingFiles() {
        const targets = allFails.filter(f => !f.fileExists);
        if (!targets.length) { showToast('파일 없는 항목이 없습니다.'); return; }
        if (!confirm(targets.length + '건을 삭제하시겠습니까?')) return;
        let done = 0;
        for (const f of targets) {
            const res = await fetch('<c:url value="/api/rag/admin/failed-documents/"/>' + encodeURIComponent(f.registryKey), { method: 'DELETE' });
            if (res.ok) done++;
        }
        allFails = allFails.filter(f => f.fileExists);
        filteredFails = filteredFails.filter(f => f.fileExists);
        document.getElementById('tab-fail-cnt').textContent = allFails.length;
        renderFailPage();
        showToast(done + '건 삭제 완료');
    }

    async function deleteFailedDoc(registryKey, btn) {
        if (!confirm('실패 목록에서 삭제하시겠습니까?\n(파일이 없는 항목만 삭제됩니다)')) return;
        btn.disabled = true;
        const res = await fetch('<c:url value="/api/rag/admin/failed-documents/"/>' + encodeURIComponent(registryKey), { method: 'DELETE' });
        if (res.ok) {
            allFails = allFails.filter(f => f.registryKey !== registryKey);
            filteredFails = filteredFails.filter(f => f.registryKey !== registryKey);
            document.getElementById('tab-fail-cnt').textContent = allFails.length;
            renderFailPage();
            showToast('삭제 완료');
        } else {
            btn.disabled = false;
            showToast('삭제 실패');
        }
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

    // ── 실패 파일 단독 재시도 ──────────────────────────────────
    async function retryIndexFile(fileName, btn) {
        btn.disabled = true;
        btn.textContent = '처리 중...';
        try {
            const res = await fetch('<c:url value="/api/rag/admin/reindex-file"/>', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ fileName })
            });
            const data = await res.json();
            if (data.status === 'ok') {
                showToast('✓ ' + fileName + ' — ' + data.chunks + '청크 색인 완료');
                loadDocuments();
            } else {
                showToast('✗ 재시도 실패: ' + (data.reason || '알 수 없음'));
                btn.disabled = false;
                btn.textContent = '재시도';
            }
        } catch (e) {
            showToast('오류: ' + e.message);
            btn.disabled = false;
            btn.textContent = '재시도';
        }
    }

    // ── PDF 증분 색인 ──────────────────────────────────────────
    async function triggerManualSync() {
        try {
            showToast('PDF 폴더 스캔 및 증분 색인을 시작합니다...');
            const res = await fetch('<c:url value="/api/rag/admin/sync-now"/>', { method: 'POST' });
            showToast(await res.text());
            loadDocuments();
        } catch (e) { showToast('동기화 오류: ' + e.message); }
    }

    // ── 게시판 색인 ────────────────────────────────────────────
    let bbsConfigs = [];

    async function loadBbsConfigs() {
        try {
            const res = await fetch('<c:url value="/api/rag/admin/bbs-configs"/>');
            bbsConfigs = await res.json();
            renderBbsConfigs();
            updateBbsSyncStatus();
        } catch (e) { showToast('게시판 설정 조회 실패: ' + e.message); }
    }

    function renderBbsConfigs() {
        const tbody = document.getElementById('bbsConfigBody');
        if (!bbsConfigs.length) {
            tbody.innerHTML = '<tr><td colspan="5" style="text-align:center;color:#94A3B8;padding:16px;">등록된 게시판이 없습니다.</td></tr>';
            return;
        }
        tbody.innerHTML = bbsConfigs.map(c =>
            '<tr>'
            + '<td><code style="font-size:12px;">' + c.bbsId + '</code></td>'
            + '<td>' + (c.description || '') + '</td>'
            + '<td style="text-align:center;"><span style="font-size:11px;font-weight:700;color:' + (c.enabled ? '#059669' : '#94A3B8') + ';">' + (c.enabled ? '활성' : '비활성') + '</span></td>'
            + '<td style="text-align:center;"><button onclick="loadBbsPosts(\'' + c.bbsId + '\')" style="font-size:11px;padding:2px 7px;background:#EFF6FF;color:#2563EB;border:1px solid #BFDBFE;border-radius:5px;cursor:pointer;">게시글</button></td>'
            + '<td style="text-align:center;"><button onclick="removeBbsConfig(\'' + c.bbsId + '\')" style="font-size:11px;padding:2px 7px;background:#FEF2F2;color:#DC2626;border:1px solid #FECACA;border-radius:5px;cursor:pointer;">삭제</button></td>'
            + '</tr>'
        ).join('');
    }

    // ── 게시글 등록/수정 폼 ────────────────────────────────────────
    let postFormMode = 'create';
    let postFormDocId = '';
    const BBS_POSTS_URL = '<c:url value="/api/rag/admin/bbs-posts"/>';

    function openCreateForm() {
        postFormMode = 'create';
        postFormDocId = '';
        document.getElementById('postFormLabel').textContent = '새 게시글 등록';
        document.getElementById('postFormSubmitBtn').textContent = '등록 및 색인';
        document.getElementById('newPostTitle').value = '';
        document.getElementById('newPostContent').value = '';
        document.getElementById('newPostFile').value = '';
        document.getElementById('postFormAttachList').style.display = 'none';
        document.getElementById('postFormAttachItems').innerHTML = '';
        document.getElementById('bbsPostForm').style.display = '';
        document.getElementById('newPostTitle').focus();
    }

    async function editPost(docId) {
        try {
            const res = await fetch(BBS_POSTS_URL.replace(/\/$/, '') + '/' + encodeURIComponent(docId));
            if (!res.ok) { showToast('게시글 조회 실패'); return; }
            const post = await res.json();
            postFormMode = 'edit';
            postFormDocId = docId;
            document.getElementById('postFormLabel').textContent = '게시글 수정 — ' + docId;
            document.getElementById('postFormSubmitBtn').textContent = '수정 및 재색인';
            document.getElementById('newPostTitle').value = post.title || '';
            document.getElementById('newPostContent').value = post.content || '';
            document.getElementById('newPostFile').value = '';
            await loadFormAttachments(docId);
            document.getElementById('bbsPostForm').style.display = '';
            document.getElementById('newPostTitle').focus();
            document.getElementById('bbsPostForm').scrollIntoView({behavior:'smooth', block:'nearest'});
        } catch (e) { showToast('수정 폼 열기 실패: ' + e.message); }
    }

    async function loadFormAttachments(docId) {
        const listDiv  = document.getElementById('postFormAttachList');
        const itemsDiv = document.getElementById('postFormAttachItems');
        try {
            const res = await fetch(BBS_POSTS_URL.replace(/\/$/, '') + '/' + encodeURIComponent(docId) + '/attachments');
            const attaches = await res.json();
            const active = attaches.filter(a => a.delYn !== 'Y');
            if (!active.length) { listDiv.style.display = 'none'; return; }
            itemsDiv.innerHTML = active.map(a => {
                const nm = a.origName || a.filePath.split('/').pop();
                const displayNm = nm.replace(/\.[^.]+$/, '');
                return '<div style="display:flex;justify-content:space-between;align-items:center;padding:3px 0;border-bottom:1px solid #F1F5F9;">'
                + '<span style="font-size:12px;color:#334155;" title="' + nm + '">' + displayNm + '</span>'
                + '<button onclick="deleteFormAttach(\'' + a.filePath.replace(/'/g,"&#39;") + '\')" '
                +   'style="font-size:11px;padding:2px 5px;background:#FEF2F2;color:#DC2626;border:1px solid #FECACA;border-radius:4px;cursor:pointer;">삭제</button>'
                + '</div>';
            }).join('');
            listDiv.style.display = '';
        } catch (e) { listDiv.style.display = 'none'; }
    }

    async function deleteFormAttach(filePath) {
        if (!confirm('첨부파일을 삭제하시겠습니까?')) return;
        try {
            const res = await fetch('<c:url value="/api/rag/admin/bbs-attach"/>?docId=' + encodeURIComponent(postFormDocId) + '&filePath=' + encodeURIComponent(filePath), { method: 'DELETE' });
            showToast(await res.text());
            await loadFormAttachments(postFormDocId);
        } catch (e) { showToast('삭제 실패: ' + e.message); }
    }

    function closePostForm() {
        document.getElementById('bbsPostForm').style.display = 'none';
        postFormMode = 'create'; postFormDocId = '';
    }

    async function submitPost() {
        const title   = document.getElementById('newPostTitle').value.trim();
        const content = document.getElementById('newPostContent').value.trim();
        const fileInput = document.getElementById('newPostFile');
        if (!title) { showToast('제목을 입력하세요.'); return; }
        try {
            let docId;
            if (postFormMode === 'create') {
                showToast('등록 중...');
                const res = await fetch(BBS_POSTS_URL, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ bbsId: currentBbsId, title: title, content: content })
                });
                if (!res.ok) { showToast(await res.text()); return; }
                const data = await res.json();
                docId = data.docId;
                showToast('등록 완료: ' + data.title + ' (No.' + data.pstOrno + ')');
            } else {
                showToast('수정 중...');
                const res = await fetch(BBS_POSTS_URL.replace(/\/$/, '') + '/' + encodeURIComponent(postFormDocId), {
                    method: 'PUT',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ title: title, content: content })
                });
                if (!res.ok) { showToast(await res.text()); return; }
                docId = postFormDocId;
                showToast(await res.text());
            }
            if (fileInput.files.length) {
                showToast('파일 업로드 중...');
                const fd = new FormData();
                fd.append('docId', docId);
                fd.append('file', fileInput.files[0]);
                const fres = await fetch('<c:url value="/api/rag/admin/bbs-attach"/>', { method: 'POST', body: fd });
                showToast(await fres.text());
            }
            closePostForm();
            loadBbsPosts(currentBbsId);
            loadDocuments();
        } catch (e) { showToast('처리 실패: ' + e.message); }
    }

    // ── 게시글 목록 ────────────────────────────────────────────────
    let currentBbsId = '';
    let allPosts = [], filteredPosts = [];

    function onBbsPostSearch() {
        const kw = document.getElementById('bbsPostSearchInput').value.trim().toLowerCase();
        filteredPosts = kw ? allPosts.filter(p => (p.title || '').toLowerCase().includes(kw)) : allPosts;
        renderBbsPosts();
    }

    function renderBbsPosts() {
        const tbody = document.getElementById('bbsPostBody');
        document.getElementById('bbsPostPanelTitle').textContent =
            currentBbsId + ' 게시글 (' + allPosts.length + '건' + (filteredPosts.length < allPosts.length ? ', 검색 ' + filteredPosts.length + '건' : '') + ')';
        if (!filteredPosts.length) {
            tbody.innerHTML = '<tr><td colspan="6" style="text-align:center;color:#94A3B8;padding:14px;">' + (allPosts.length ? '검색 결과 없음' : '게시글이 없습니다.') + '</td></tr>';
            return;
        }
        tbody.innerHTML = filteredPosts.map(p =>
            '<tr>'
            + '<td style="font-family:monospace;font-size:12px;">' + (p.pstOrno || '') + '</td>'
            + '<td title="' + (p.title||'').replace(/"/g,'&quot;') + '">' + (p.title || '') + '</td>'
            + '<td style="text-align:center;"><span style="font-size:11px;font-weight:700;color:' + (p.indexed ? '#059669' : '#94A3B8') + ';">' + (p.indexed ? '완료' : '-') + '</span></td>'
            + '<td style="text-align:center;">'
            +   (p.indexed
                ? '<button onclick="viewPostChunks(\'' + p.docId + '\',\'' + (p.title||'').replace(/'/g,"&#39;") + '\')" style="font-size:11px;padding:2px 7px;background:#F0FDF4;color:#059669;border:1px solid #BBF7D0;border-radius:5px;cursor:pointer;">청크</button>'
                : '<span style="font-size:11px;color:#CBD5E1;">-</span>')
            + '</td>'
            + '<td style="text-align:center;"><button onclick="editPost(\'' + p.docId + '\')" style="font-size:11px;padding:2px 7px;background:#FFF7ED;color:#C2410C;border:1px solid #FED7AA;border-radius:5px;cursor:pointer;">수정</button></td>'
            + '<td style="text-align:center;"><button onclick="deletePost(\'' + p.docId + '\')" style="font-size:11px;padding:2px 7px;background:#FEF2F2;color:#DC2626;border:1px solid #FECACA;border-radius:5px;cursor:pointer;">삭제</button></td>'
            + '</tr>'
        ).join('');
    }

    async function loadBbsPosts(bbsId) {
        currentBbsId = bbsId;
        try {
            const res = await fetch('<c:url value="/api/rag/admin/bbs-posts"/>?bbsId=' + encodeURIComponent(bbsId));
            allPosts = await res.json();
            filteredPosts = allPosts;
            document.getElementById('bbsPostSearchInput').value = '';
            renderBbsPosts();
            document.getElementById('bbsPostPanel').style.display = '';
        } catch (e) { showToast('게시글 조회 실패: ' + e.message); }
    }

    // ── 게시글 청크 확인 → 오른쪽 패널에 표시 ─────────────────────
    async function viewPostChunks(docId, title) {
        document.getElementById('bbsChunkTitle').textContent = title || docId;
        document.getElementById('bbsChunkBadge').textContent = '';
        const listEl = document.getElementById('bbsChunkViewList');
        listEl.innerHTML = '<div class="empty-box">청크를 불러오는 중...</div>';
        try {
            const res = await fetch('<c:url value="/api/rag/admin/bbs-posts/"/>'.replace(/\/$/, '') + '/' + encodeURIComponent(docId) + '/chunks');
            const chunks = await res.json();
            document.getElementById('bbsChunkBadge').textContent = chunks.length + '개 청크';
            if (!chunks.length) {
                listEl.innerHTML = '<div class="empty-box">색인된 청크가 없습니다.</div>';
            } else {
                listEl.innerHTML = chunks.map((c, i) => {
                    const srcLabel = c.sourceFile
                        ? '<span style="background:#EDE9FE;color:#6D28D9;border-radius:4px;padding:1px 5px;margin-right:4px;font-size:10px;">' + c.sourceFile + '</span>'
                        : '';
                    const titlePart = (c.articleTitle || '') + (c.pageNumber ? ' · p.' + c.pageNumber : '');
                    return '<div style="border:1px solid #E2E8F0;border-radius:7px;padding:8px 10px;background:#F8FAFC;">'
                        + '<div style="font-size:11px;font-weight:700;color:#475569;margin-bottom:3px;">'
                        +   '[' + (i+1) + '] ' + srcLabel + titlePart
                        + '</div>'
                        + '<div style="font-size:12px;color:#334155;line-height:1.5;white-space:pre-wrap;">' + (c.content || '') + '</div>'
                        + '</div>';
                }).join('');
            }
            listEl.scrollTop = 0;
        } catch (e) { listEl.innerHTML = '<div class="empty-box" style="color:#DC2626;">청크 조회 오류: ' + e.message + '</div>'; }
    }

    // ── 게시글 삭제 ────────────────────────────────────────────────
    async function deletePost(docId) {
        if (!confirm(docId + ' 게시글을 삭제하시겠습니까?\n(DB 논리삭제 + Lucene 색인 제거)')) return;
        try {
            const res = await fetch('<c:url value="/api/rag/admin/bbs-posts/"/>'.replace(/\/$/, '') + '/' + encodeURIComponent(docId), { method: 'DELETE' });
            showToast(await res.text());
            loadBbsPosts(currentBbsId);
            loadDocuments();
        } catch (e) { showToast('삭제 실패: ' + e.message); }
    }

    // ── 파일 첨부 모달 ─────────────────────────────────────────────
    let attachDocId = '';

    async function openAttachModal(docId) {
        attachDocId = docId;
        document.getElementById('attachModalDocId').textContent = 'docId: ' + docId;
        document.getElementById('attachFileInput').value = '';
        const listEl = document.getElementById('bbsAttachList');
        listEl.innerHTML = '로딩 중...';
        document.getElementById('bbsAttachModal').style.display = 'flex';
        try {
            const res = await fetch('<c:url value="/api/rag/admin/bbs-posts/"/>'.replace(/\/$/, '') + '/' + encodeURIComponent(docId) + '/attachments');
            const attaches = await res.json();
            if (!attaches.length) { listEl.innerHTML = '<div style="color:#94A3B8;font-size:12px;">등록된 첨부파일 없음</div>'; return; }
            listEl.innerHTML = '<div style="font-size:11px;font-weight:700;color:#475569;margin-bottom:6px;">등록된 첨부파일</div>'
                + attaches.filter(a => a.delYn !== 'Y').map(a =>
                    '<div style="display:flex;justify-content:space-between;align-items:center;padding:4px 0;border-bottom:1px solid #F1F5F9;">'
                    + '<span style="font-size:12px;">' + (a.origName || a.filePath) + '</span>'
                    + '<button onclick="deleteAttach(\'' + a.filePath + '\')" style="font-size:11px;padding:2px 6px;background:#FEF2F2;color:#DC2626;border:1px solid #FECACA;border-radius:4px;cursor:pointer;">삭제</button>'
                    + '</div>'
                ).join('');
        } catch (e) { listEl.innerHTML = ''; }
    }

    function closeAttachModal() {
        document.getElementById('bbsAttachModal').style.display = 'none';
        attachDocId = '';
    }

    async function submitAttach() {
        const fileInput = document.getElementById('attachFileInput');
        if (!fileInput.files.length) { showToast('파일을 선택하세요.'); return; }
        const formData = new FormData();
        formData.append('docId', attachDocId);
        formData.append('file', fileInput.files[0]);
        try {
            showToast('파일 등록 및 재색인 중...');
            const res = await fetch('<c:url value="/api/rag/admin/bbs-attach"/>', { method: 'POST', body: formData });
            showToast(await res.text());
            closeAttachModal();
            loadDocuments();
        } catch (e) { showToast('등록 실패: ' + e.message); }
    }

    async function deleteAttach(filePath) {
        if (!confirm('첨부파일을 삭제하고 재색인하시겠습니까?')) return;
        try {
            const res = await fetch('<c:url value="/api/rag/admin/bbs-attach"/>?docId=' + encodeURIComponent(attachDocId) + '&filePath=' + encodeURIComponent(filePath), { method: 'DELETE' });
            showToast(await res.text());
            openAttachModal(attachDocId);
        } catch (e) { showToast('삭제 실패: ' + e.message); }
    }

    async function addBbsConfig() {
        const bbsId = document.getElementById('bbsIdInput').value.trim();
        const desc  = document.getElementById('bbsDescInput').value.trim();
        const enabled = document.getElementById('bbsEnabledInput').checked;
        if (!bbsId) { showToast('BBS_ID를 입력하세요.'); return; }
        try {
            const res = await fetch('<c:url value="/api/rag/admin/bbs-configs"/>', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ bbsId: bbsId, description: desc, enabled: enabled })
            });
            showToast(await res.text());
            document.getElementById('bbsIdInput').value = '';
            document.getElementById('bbsDescInput').value = '';
            loadBbsConfigs();
        } catch (e) { showToast('추가 실패: ' + e.message); }
    }

    const BBS_CFG_URL = '<c:url value="/api/rag/admin/bbs-configs"/>';

    async function removeBbsConfig(bbsId) {
        if (!confirm(bbsId + ' 색인 설정을 삭제하시겠습니까?')) return;
        try {
            const res = await fetch(BBS_CFG_URL + '/' + encodeURIComponent(bbsId), { method: 'DELETE' });
            showToast(await res.text());
            loadBbsConfigs();
        } catch (e) { showToast('삭제 실패: ' + e.message); }
    }

    let bbsSyncPoller = null;

    async function triggerBbsSync() {
        try {
            showToast('게시판 동기화를 요청합니다...');
            const res = await fetch('<c:url value="/api/rag/admin/bbs-sync"/>', { method: 'POST' });
            const msg = await res.text();
            if (!res.ok) { showToast(msg); return; }
            showToast(msg);
            startBbsSyncPolling();
        } catch (e) { showToast('동기화 오류: ' + e.message); }
    }

    function startBbsSyncPolling() {
        if (bbsSyncPoller) return;
        bbsSyncPoller = setInterval(async () => {
            await updateBbsSyncStatus();
            const el = document.getElementById('bbsSyncStatus');
            if (el && !el.dataset.syncing) {
                clearInterval(bbsSyncPoller);
                bbsSyncPoller = null;
                showToast('게시판 동기화 완료');
            }
        }, 2000);
    }

    async function updateBbsSyncStatus() {
        try {
            const res = await fetch('<c:url value="/api/rag/admin/bbs-sync/status"/>');
            const data = await res.json();
            const el = document.getElementById('bbsSyncStatus');
            if (!el) return;
            el.textContent = data.syncing ? '동기화 중...' : '총 ' + data.configs + '개 보드 등록';
            el.style.color = data.syncing ? '#D97706' : '';
            el.dataset.syncing = data.syncing ? '1' : '';
        } catch (_) {}
    }

    window.addEventListener('DOMContentLoaded', loadDocuments);
</script>

</body>
</html>
