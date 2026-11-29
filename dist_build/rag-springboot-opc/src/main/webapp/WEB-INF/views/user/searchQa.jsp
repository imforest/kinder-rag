<%@ page language="java" contentType="text/html; charset=UTF-8" pageEncoding="UTF-8"%>
<%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>

<!DOCTYPE html>
<html lang="ko">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>K-RAG User</title>

    <!-- CSS 포함 (Spring Boot static 기준) -->
    <link rel="stylesheet" href="<c:url value='/css/rag-style.css'/>">
</head>
<body>

<header class="navbar">
    <div class="nav-inner">
        <div class="brand-box">
            <div class="brand-logo">K</div>
            <span class="brand-title">K-RAG <span class="brand-sub">edmgr.kr 교육 매뉴얼 지식 포털</span></span>
        </div>
        <div class="nav-actions">
            <div class="status-pill">
                <span class="pulse-dot"></span>
                <span>Gemma4 31B + Lucene 9.12</span>
            </div>
            <a href="<c:url value='/admin/chunks'/>" class="nav-link">관리자 콘솔 이동 &rarr;</a>
        </div>
    </div>
</header>

<main class="container">
    <section class="search-card">
        <label for="queryInput" class="search-label">교육 플랫폼 운영 매뉴얼 및 행정데이터 표준화 질의</label>
        <div class="search-row">
            <input type="text" id="queryInput" placeholder="예: 교육데이터플랫폼 사용자 권한 신청 및 승인 절차를 알려주세요"
                   onkeydown="if(event.key === 'Enter') startRagStream();"
                   class="search-input">
            <button id="askBtn" onclick="startRagStream()" class="btn-primary">질문하기</button>
        </div>
        <div class="quick-tags">
            <span>추천 질문:</span>
            <button class="tag-btn" onclick="setQueryAndRun('교육데이터플랫폼 주요 기능과 사용자 매뉴얼 안내')">#교육데이터플랫폼_매뉴얼</button>
            <button class="tag-btn" onclick="setQueryAndRun('교육행정데이터 표준화 가이드라인의 핵심 원칙은?')">#행정데이터_표준화</button>
            <button class="tag-btn" onclick="setQueryAndRun('통계분석 활용 가이드 주요 내용 요약')">#통계분석_가이드</button>
        </div>
    </section>

    <div id="agentStatusBanner" class="agent-banner hidden">
        <div class="agent-left">
            <div id="agentSpinner" class="spinner"></div>
            <span id="agentStatusText">Agent 파이프라인 준비 중...</span>
        </div>
        <span id="verificationBadge" class="verify-badge hidden"></span>
    </div>

    <div class="workspace-grid">
        <div class="panel-card answer-card">
            <div>
                <div class="card-header">
                    <div class="ai-badge-wrap">
                        <span class="ai-icon">AI</span>
                        <h2 class="card-title">Gemma4 31B 근거 기반 답변</h2>
                    </div>
                    <span class="card-meta">Top-5 하이브리드 검색 기반</span>
                </div>
                <div id="answerOutput" class="answer-body">질문을 입력하시면 에이전트가 관련 교육 매뉴얼 Top-5를 탐색한 뒤 실시간으로 답변을 생성합니다.</div>
            </div>
            <div id="verificationReasonBox" class="verify-reason hidden"></div>
        </div>

        <div class="sources-panel">
            <div class="card-header" style="margin-bottom:0; border:none; padding-bottom:4px;">
                <h3 class="card-title" style="font-size:13px; color:#475569;">참조된 Top-5 근거 문서 청크</h3>
                <span class="card-meta">파일명 클릭 시 원문 대조</span>
            </div>
            <div id="top5Container" class="sources-panel">
                <div class="empty-box">검색된 근거 문서 청크가 이곳에 표시됩니다.</div>
            </div>
        </div>
    </div>

    <section id="previewPanel" class="preview-panel hidden">
        <div class="card-header">
            <div>
                <span id="previewDocBadge" class="preview-doc-badge"></span>
                <h4 id="previewArticleTitle" class="preview-title"></h4>
            </div>
            <button onclick="document.getElementById('previewPanel').classList.add('hidden')" class="btn-close">닫기</button>
        </div>
        <div class="highlight-box">
            <mark id="previewHighlightText" class="highlight-mark"></mark>
        </div>
    </section>
</main>

<script>
    let activeEventSource = null;
    let currentSources = [];

    function setQueryAndRun(q) {
        document.getElementById('queryInput').value = q;
        startRagStream();
    }

    function startRagStream() {
        const query = document.getElementById('queryInput').value.trim();
        if (!query) return;

        if (activeEventSource) activeEventSource.close();

        const statusBanner = document.getElementById('agentStatusBanner');
        const statusText = document.getElementById('agentStatusText');
        const spinner = document.getElementById('agentSpinner');
        const verifyBadge = document.getElementById('verificationBadge');
        const verifyReasonBox = document.getElementById('verificationReasonBox');
        const answerOutput = document.getElementById('answerOutput');
        const top5Container = document.getElementById('top5Container');

        statusBanner.classList.remove('hidden');
        spinner.classList.remove('stopped');
        verifyBadge.classList.add('hidden');
        verifyReasonBox.classList.add('hidden');
        answerOutput.textContent = '';
        top5Container.innerHTML = '<div class="empty-box">관련 매뉴얼 청크를 검색하고 있습니다...</div>';

        const url = '<c:url value="/api/chat/stream"/>?query=' + encodeURIComponent(query);
        activeEventSource = new EventSource(url);

        activeEventSource.addEventListener('status', function(e) {
            statusText.textContent = e.data;
        });

        activeEventSource.addEventListener('sources', function(e) {
            currentSources = JSON.parse(e.data);
            renderTop5Sources(currentSources);
        });

        activeEventSource.addEventListener('token', function(e) {
            answerOutput.textContent += e.data;
        });

        activeEventSource.addEventListener('verification', function(e) {
            const res = JSON.parse(e.data);
            verifyBadge.classList.remove('hidden');
            verifyBadge.textContent = (res.grounded ? '검증 통과 · ' : '주의 필요 · ') + res.confidenceScore + '%';
            verifyReasonBox.classList.remove('hidden');
            verifyReasonBox.innerHTML = '<strong>[Agent 03 근거 검증 결과]</strong> ' + res.reason;
        });

        activeEventSource.addEventListener('done', function() {
            spinner.classList.add('stopped');
            activeEventSource.close();
        });

        activeEventSource.addEventListener('error', function(e) {
            spinner.classList.add('stopped');
            if (e.data) statusText.textContent = e.data;
            activeEventSource.close();
        });
    }

    function renderTop5Sources(sources) {
        const container = document.getElementById('top5Container');
        if (!sources || sources.length === 0) {
            container.innerHTML = '<div class="empty-box">일치하는 매뉴얼 청크가 없습니다.</div>';
            return;
        }
        container.innerHTML = sources.map((item, idx) => {
            const isBbs = item.sourceType === 'db_bbs';
            const pstNo = item.docId ? item.docId.replace(/^[^_]+_/, '') : '';
            // sourceFile: 신규 색인 필드. 없을 경우 articleTitle≠fileName이면 첨부파일(구버전 호환)
            const isAttach = isBbs && (!!item.sourceFile || (item.articleTitle && item.articleTitle !== item.fileName));
            // 파일 표시명: sourceFile 우선, 없으면 fileName(구 인덱스에서 attachment의 fileName = orgnl_file_nm)
            const attachDisplayName = item.sourceFile || (isAttach ? item.fileName : '');
            const refLabel = isBbs
                ? (item.bbsId || '') + ' No.' + pstNo
                : item.fileName + ' (p.' + item.pageNumber + ')';
            const articleLabel = isBbs
                ? (isAttach
                    ? attachDisplayName + ' · ' + (item.articleTitle || '') + ' (p.' + item.pageNumber + ')'
                    : '게시판 ' + (item.bbsId || '') + ' &middot; ' + (item.fileName || ''))
                : (item.articleTitle || '본문 섹션');
            const bbsBadge = isAttach
                ? '<button onclick="openSourcePreview(' + idx + ')" class="page-btn" style="background:#EDE9FE;color:#6D28D9;border-color:#DDD6FE;">' + refLabel + '</button>'
                : '<span class="page-btn" style="background:#EDE9FE;color:#6D28D9;border-color:#DDD6FE;cursor:default;">' + refLabel + '</span>';
            return '<div class="source-card">'
                + '<div class="source-top">'
                + '<span class="rank-badge">근거 ' + (idx + 1) + '</span>'
                + (isBbs
                    ? bbsBadge
                    : '<button onclick="openSourcePreview(' + idx + ')" class="page-btn">' + refLabel + '</button>')
                + '</div>'
                + '<h4 class="source-article">' + articleLabel + '</h4>'
                + '<p class="source-snippet">' + (item.content || '') + '</p>'
                + '</div>';
        }).join('');
    }

    function openSourcePreview(idx) {
        const item = currentSources[idx];
        if (!item) return;
        const isBbs = item.sourceType === 'db_bbs';
        const isBbsAttach = isBbs && (!!item.sourceFile || (item.articleTitle && item.articleTitle !== item.fileName));
        // 파일명 뱃지: sourceFile 우선, 없으면 fileName(구 인덱스에서 attachment의 fileName = orgnl_file_nm)
        const badgeText = isBbsAttach
            ? (item.sourceFile || item.fileName) + ' · p.' + item.pageNumber
            : item.fileName + ' · Page ' + item.pageNumber;
        document.getElementById('previewDocBadge').textContent = badgeText;
        document.getElementById('previewArticleTitle').textContent = item.articleTitle || item.fileName || '원문 내용';
        document.getElementById('previewHighlightText').textContent = item.content;
        const panel = document.getElementById('previewPanel');
        panel.classList.remove('hidden');
        panel.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    }
</script>

</body>
</html>
