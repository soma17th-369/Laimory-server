"use strict";
const $ = id => document.getElementById(id);
let bootstrap, catalog = [], config, notices = [], inquiries = [], thumbnailTarget = null;

function status(message, error = false) {
  $("status").textContent = message;
  $("status").dataset.error = String(error);
}

// 서버의 Long 계약은 유지한다. JSON 정수 원문을 사용해 2^53 이상에서도 반올림하지 않는다.
function parseResponse(text) {
  return JSON.parse(text, (key, value, context) => {
    if (["minAppVersion", "recommendAppVersion"].includes(key) && typeof value === "number") {
      if (context?.source) return context.source;
      if (Number.isSafeInteger(value)) return String(value);
      throw new Error("정확한 Long 조회를 지원하는 최신 브라우저가 필요합니다.");
    }
    return value;
  });
}

async function api(path, options = {}) {
  const response = await fetch(path, {credentials: "same-origin", cache: "no-store", ...options});
  let data;
  try { data = parseResponse(await response.text()); }
  catch (error) { throw new Error(`${error.message} (HTTP ${response.status})`); }
  if (!response.ok || data.header?.code !== 0) {
    throw new Error(`${data.header?.message || "요청 실패"} (HTTP ${response.status}, 요청 ID: ${response.headers.get("Transaction-Id") || "없음"})`);
  }
  return data.body;
}

function writeOptions(method, body) {
  return {method, headers: {"Content-Type": "application/json", [bootstrap.headerName]: bootstrap.token}, body};
}

function describe(doc) {
  return doc ? `${doc.termType} · ${doc.version}\n${doc.title}\n${doc.contentUrl}` : "등록된 문서가 없습니다.";
}

function httpsUrl(value) {
  const url = new URL(value);
  if (url.protocol !== "https:" || !url.hostname) throw new Error("호스트가 있는 절대 HTTPS URL을 입력해주세요.");
  return url;
}

function showCurrent() {
  const current = catalog.find(group => group.termType === $("term-type").value)?.current;
  $("current-term").textContent = describe(current);
  $("current-url").hidden = true;
  if (current) {
    try { $("current-url").href = httpsUrl(current.contentUrl).href; $("current-url").hidden = false; }
    catch { /* 오래된 잘못된 seed URL도 실행 가능한 링크로 만들지 않는다. */ }
  }
  $("published").checked = false;
}

async function loadTerms() {
  catalog = await api("/admin/api/terms");
  const selection = $("term-type").value;
  $("term-type").replaceChildren(...catalog.map(group => new Option(group.termType, group.termType)));
  if (catalog.some(group => group.termType === selection)) $("term-type").value = selection;
  $("history").replaceChildren();
  for (const group of catalog) for (const doc of group.documents) {
    const row = document.createElement("tr");
    for (const value of [doc.termType, doc.version + (doc.version === group.current?.version ? " · current" : ""), doc.title]) {
      const cell = document.createElement("td"); cell.textContent = value; row.append(cell);
    }
    const cell = document.createElement("td");
    try {
      const link = document.createElement("a"); link.href = httpsUrl(doc.contentUrl).href;
      link.textContent = "원문 ↗"; link.target = "_blank"; link.rel = "noopener noreferrer"; cell.append(link);
    } catch { cell.textContent = doc.contentUrl; }
    row.append(cell); $("history").append(row);
  }
  showCurrent();
}

async function loadConfig() {
  config = await api("/admin/api/app-config");
  $("minimum").value = config.minAppVersion ?? "";
  $("recommended").value = config.recommendAppVersion ?? "";
  $("debug-message").value = config.debugTestMessage ?? "";
}

function noticeState(notice) {
  return notice.hidden ? "숨김" : "노출";
}

async function loadNotices() {
  notices = await api("/admin/api/notices");
  $("notices").replaceChildren();
  for (const notice of notices) {
    const row = document.createElement("tr");
    for (const value of [String(notice.noticeId), notice.title]) {
      const cell = document.createElement("td"); cell.textContent = value; row.append(cell);
    }
    const urlCell = document.createElement("td");
    try {
      const link = document.createElement("a"); link.href = httpsUrl(notice.contentUrl).href;
      link.textContent = "원문 ↗"; link.target = "_blank"; link.rel = "noopener noreferrer"; urlCell.append(link);
    } catch { urlCell.textContent = notice.contentUrl; }
    row.append(urlCell);
    for (const value of [noticeState(notice), notice.popup ? "지정" : "-"]) {
      const cell = document.createElement("td"); cell.textContent = value; row.append(cell);
    }
    const thumbnailCell = document.createElement("td");
    if (notice.thumbnailUrl) {
      const image = document.createElement("img"); image.src = notice.thumbnailUrl; image.alt = `#${notice.noticeId} 썸네일`;
      image.loading = "lazy"; image.className = "thumbnail"; thumbnailCell.append(image);
    } else thumbnailCell.textContent = "-";
    const createdCell = document.createElement("td"); createdCell.textContent = shortDate(notice.createdAt);
    row.append(thumbnailCell, createdCell);
    const actions = document.createElement("td");
    const edit = document.createElement("button"); edit.type = "button"; edit.className = "secondary"; edit.textContent = "수정";
    edit.addEventListener("click", () => startNoticeEdit(notice));
    const toggle = document.createElement("button"); toggle.type = "button"; toggle.className = "secondary";
    toggle.textContent = notice.hidden ? "다시 노출" : "숨기기";
    toggle.addEventListener("click", () => changeNoticeVisibility(notice));
    const thumbnail = document.createElement("button"); thumbnail.type = "button"; thumbnail.className = "secondary";
    thumbnail.textContent = notice.thumbnailUrl ? "썸네일 교체" : "썸네일 올리기";
    thumbnail.addEventListener("click", () => { thumbnailTarget = notice; $("notice-thumbnail-file").click(); });
    const popup = document.createElement("button"); popup.type = "button"; popup.className = "secondary";
    popup.textContent = notice.popup ? "팝업 해제" : "팝업 지정";
    // 서버도 썸네일 없는 지정을 400으로 거절한다 — 버튼에서 미리 이유를 보여준다.
    if (!notice.popup && !notice.thumbnailUrl) { popup.disabled = true; popup.title = "썸네일을 먼저 올려주세요."; }
    popup.addEventListener("click", () => changeNoticePopup(notice));
    actions.append(edit, " ", toggle, " ", thumbnail, " ", popup); row.append(actions); $("notices").append(row);
  }
}

function startNoticeEdit(notice) {
  $("notice-id").value = notice.noticeId; $("notice-title").value = notice.title; $("notice-url").value = notice.contentUrl;
  $("notice-submit").textContent = "수정 내용 확인"; $("notice-cancel").hidden = false; $("notice-title").focus();
}

function resetNoticeForm() {
  $("notice-form").reset(); $("notice-id").value = "";
  $("notice-submit").textContent = "등록 내용 확인"; $("notice-cancel").hidden = true;
}

async function changeNoticeVisibility(notice) {
  $("notice-fields").disabled = true;
  try {
    const hidden = !notice.hidden;
    if (!await confirmChange(`#${notice.noticeId} ${notice.title}\n${noticeState(notice)} → ${hidden ? "숨김" : "노출"}`,
      hidden ? "숨기면 앱 공지 목록에서 즉시 사라집니다. 다시 노출할 수 있습니다." : "다시 노출하면 앱 목록에 즉시 나타납니다.")) return;
    await api(`/admin/api/notices/${encodeURIComponent(notice.noticeId)}/visibility`, writeOptions("PUT", JSON.stringify({hidden})));
    status(`#${notice.noticeId} ${noticeState({hidden})} 처리 완료`);
    await loadNotices();
  } catch (error) { status(`${error.message}\n통신 오류였다면 목록을 새로고침해 현재 상태를 확인하세요.`, true); }
  finally { $("notice-fields").disabled = false; }
}

async function changeNoticePopup(notice) {
  $("notice-fields").disabled = true;
  try {
    const popup = !notice.popup;
    if (!await confirmChange(`#${notice.noticeId} ${notice.title}\n팝업 ${notice.popup ? "지정" : "미지정"} → ${popup ? "지정" : "미지정"}`,
      popup ? (notice.hidden ? "숨김 상태라 다시 노출하기 전까지 앱 팝업에 뜨지 않습니다." : "다음 앱 실행부터 시작 팝업으로 뜹니다. 다른 팝업 공지는 그대로 유지됩니다.")
        : "다음 앱 실행부터 시작 팝업에서 빠집니다.")) return;
    await api(`/admin/api/notices/${encodeURIComponent(notice.noticeId)}/popup`, writeOptions("PUT", JSON.stringify({popup})));
    status(`#${notice.noticeId} 팝업 ${popup ? "지정" : "해제"} 완료`);
    await loadNotices();
  } catch (error) { status(`${error.message}\n통신 오류였다면 목록을 새로고침해 현재 상태를 확인하세요.`, true); }
  finally { $("notice-fields").disabled = false; }
}

// 발급 → S3 직접 PUT → 성공한 뒤에만 filename 저장. S3 PUT은 사진 bucket CORS가 이 관리자 origin을 허용해야 한다.
async function uploadNoticeThumbnail(notice, file) {
  $("notice-fields").disabled = true;
  try {
    if (!await confirmChange(`#${notice.noticeId} ${notice.title}\n썸네일 ${notice.thumbnailUrl ? "교체" : "등록"}: ${file.name} (${Math.ceil(file.size / 1024)}KB)`,
      notice.popup ? "팝업 지정 공지라 다음 앱 실행부터 새 썸네일로 뜹니다." : "팝업으로 지정하기 전에는 앱에 보이지 않습니다.")) return;
    const upload = await api("/admin/api/notices/thumbnail-uploads",
      writeOptions("POST", JSON.stringify({contentType: file.type, size: file.size})));
    let stored;
    try { stored = await fetch(upload.uploadUrl, {method: "PUT", headers: {"Content-Type": file.type}, body: file}); }
    catch { throw new Error("S3 업로드 요청이 실패했습니다. 사진 bucket CORS 설정 또는 네트워크 연결을 확인하세요. 썸네일은 바뀌지 않았습니다."); }
    if (!stored.ok) throw new Error(`S3 업로드 실패 (HTTP ${stored.status}). 썸네일은 바뀌지 않았습니다.`);
    await api(`/admin/api/notices/${encodeURIComponent(notice.noticeId)}/thumbnail`,
      writeOptions("PUT", JSON.stringify({filename: upload.filename})));
    status(`#${notice.noticeId} 썸네일 ${notice.thumbnailUrl ? "교체" : "등록"} 완료`);
    await loadNotices();
  } catch (error) { status(`${error.message}\n통신 오류였다면 목록을 새로고침해 현재 상태를 확인하세요.`, true); }
  finally { $("notice-fields").disabled = false; }
}

$("notice-thumbnail-file").addEventListener("change", () => {
  const file = $("notice-thumbnail-file").files[0], notice = thumbnailTarget;
  $("notice-thumbnail-file").value = ""; thumbnailTarget = null;
  if (file && notice) uploadNoticeThumbnail(notice, file);
});

function shortDate(value) {
  return (value ?? "").replace("T", " ").slice(0, 16);
}

async function loadInquiries() {
  inquiries = await api("/admin/api/inquiries");
  $("inquiries").replaceChildren();
  const unansweredOnly = $("inquiry-unanswered-only").checked;
  for (const inquiry of inquiries) {
    if (unansweredOnly && inquiry.answeredAt) continue;
    const row = document.createElement("tr");
    for (const value of [String(inquiry.inquiryId), inquiry.email, inquiry.title,
      shortDate(inquiry.createdAt), inquiry.answeredAt ? `처리됨 ${shortDate(inquiry.answeredAt)}` : "미처리"]) {
      const cell = document.createElement("td"); cell.textContent = value; row.append(cell);
    }
    const actions = document.createElement("td");
    const detail = document.createElement("button"); detail.type = "button"; detail.className = "secondary"; detail.textContent = "상세";
    detail.addEventListener("click", () => showInquiry(inquiry.inquiryId));
    const toggle = document.createElement("button"); toggle.type = "button"; toggle.className = "secondary";
    toggle.textContent = inquiry.answeredAt ? "처리 해제" : "처리됨";
    toggle.addEventListener("click", () => changeInquiryAnswered(inquiry));
    actions.append(detail, " ", toggle); row.append(actions); $("inquiries").append(row);
  }
}

async function showInquiry(inquiryId) {
  try {
    const detail = await api(`/admin/api/inquiries/${encodeURIComponent(inquiryId)}`);
    $("inquiry-detail-title").textContent = `#${detail.inquiry.inquiryId} · ${detail.inquiry.title}`;
    $("inquiry-detail-meta").textContent = `${detail.inquiry.email} · ${shortDate(detail.inquiry.createdAt)}`;
    $("inquiry-detail-description").textContent = detail.inquiry.description;
    $("inquiry-detail-attachments").replaceChildren(...detail.attachments.map(attachment => {
      const link = document.createElement("a"); link.href = attachment.viewUrl; link.target = "_blank"; link.rel = "noopener noreferrer";
      const image = document.createElement("img"); image.src = attachment.viewUrl; image.alt = attachment.filename; image.loading = "lazy";
      link.append(image); return link;
    }));
    $("inquiry-detail").hidden = false;
    $("inquiry-detail").scrollIntoView({block: "nearest"});
  } catch (error) { status(error.message, true); }
}

async function changeInquiryAnswered(inquiry) {
  $("inquiry-fields").disabled = true;
  try {
    const answered = !inquiry.answeredAt;
    if (!await confirmChange(`#${inquiry.inquiryId} ${inquiry.email}\n${inquiry.answeredAt ? "처리됨" : "미처리"} → ${answered ? "처리됨" : "미처리"}`,
      answered ? "이메일로 답장을 보낸 뒤에만 처리됨으로 표시하세요. 서버는 메일을 보내지 않습니다." : "처리 표시를 해제하면 미처리 목록에 다시 나타납니다.")) return;
    await api(`/admin/api/inquiries/${encodeURIComponent(inquiry.inquiryId)}/answered`, writeOptions("PUT", JSON.stringify({answered})));
    status(`#${inquiry.inquiryId} ${answered ? "처리됨" : "미처리"}로 표시했습니다.`);
    await loadInquiries();
  } catch (error) { status(`${error.message}\n통신 오류였다면 목록을 새로고침해 현재 상태를 확인하세요.`, true); }
  finally { $("inquiry-fields").disabled = false; }
}

$("inquiry-unanswered-only").addEventListener("change", () => loadInquiries().catch(error => status(error.message, true)));

function confirmChange(details, warning) {
  $("confirm-environment").textContent = bootstrap.environment.toUpperCase();
  $("confirm-details").textContent = details;
  $("confirm-warning").textContent = warning;
  const dialog = $("confirmation"); dialog.returnValue = "cancel"; dialog.showModal();
  return new Promise(resolve => dialog.addEventListener("close", () => resolve(dialog.returnValue === "commit"), {once: true}));
}

$("term-type").addEventListener("change", showCurrent);
for (const id of ["term-version", "term-title", "term-url"]) $(id).addEventListener("input", () => $("published").checked = false);
$("open-term").addEventListener("click", () => {
  try { window.open(httpsUrl($("term-url").value).href, "_blank", "noopener,noreferrer"); }
  catch (error) { status(error.message, true); }
});

$("term-form").addEventListener("submit", async event => {
  event.preventDefault(); $("term-fields").disabled = true;
  try {
    const proposal = {termType: $("term-type").value, version: $("term-version").value, title: $("term-title").value,
      contentUrl: $("term-url").value, publicationConfirmed: $("published").checked};
    httpsUrl(proposal.contentUrl);
    const current = catalog.find(group => group.termType === proposal.termType)?.current;
    if (!await confirmChange(`현재\n${describe(current)}\n\n등록 후\n${describe(proposal)}`, "새 문서가 즉시 current가 됩니다. 기존 행으로 되돌리는 기능은 없습니다.")) return;
    await api("/admin/api/terms", writeOptions("POST", JSON.stringify(proposal)));
    $("term-form").reset();
    await loadTerms();
    const registered = catalog.find(group => group.termType === proposal.termType)?.current;
    status(`등록 완료: ${proposal.termType} ${proposal.version}. 현재 버전: ${registered?.version ?? "없음"}`);
  } catch (error) { status(`${error.message}\n통신 오류였다면 이력을 확인한 뒤 재시도하세요. 자동 재시도하지 않습니다.`, true); }
  finally { $("term-fields").disabled = false; }
});

$("notice-cancel").addEventListener("click", resetNoticeForm);
$("open-notice").addEventListener("click", () => {
  try { window.open(httpsUrl($("notice-url").value).href, "_blank", "noopener,noreferrer"); }
  catch (error) { status(error.message, true); }
});

$("notice-form").addEventListener("submit", async event => {
  event.preventDefault(); $("notice-fields").disabled = true;
  try {
    const id = $("notice-id").value;
    const proposal = {title: $("notice-title").value.trim(), contentUrl: $("notice-url").value};
    if (!proposal.title) throw new Error("제목을 입력해주세요.");
    httpsUrl(proposal.contentUrl);
    const current = id ? notices.find(notice => String(notice.noticeId) === id) : null;
    if (id && !current) throw new Error("수정 대상 공지를 목록에서 찾을 수 없습니다. 새로고침 후 다시 시도하세요.");
    const details = current
      ? `수정 전\n${current.title}\n${current.contentUrl}\n\n수정 후\n${proposal.title}\n${proposal.contentUrl}`
      : `${proposal.title}\n${proposal.contentUrl}`;
    if (!await confirmChange(details, current ? "저장 즉시 앱에 수정된 내용이 노출됩니다." : "저장 즉시 앱 공지 목록에 노출됩니다.")) return;
    if (current) await api(`/admin/api/notices/${encodeURIComponent(id)}`, writeOptions("PUT", JSON.stringify(proposal)));
    else await api("/admin/api/notices", writeOptions("POST", JSON.stringify(proposal)));
    status(`${current ? `수정 완료: #${id}` : "등록 완료:"} ${proposal.title}`);
    resetNoticeForm();
    await loadNotices();
  } catch (error) { status(`${error.message}\n통신 오류였다면 목록을 확인한 뒤 재시도하세요. 자동 재시도하지 않습니다.`, true); }
  finally { $("notice-fields").disabled = false; }
});

$("config-form").addEventListener("submit", async event => {
  event.preventDefault(); $("config-fields").disabled = true;
  try {
    const minimum = $("minimum").value, recommended = $("recommended").value;
    const maxLong = 9223372036854775807n;
    if (![minimum, recommended].every(value => /^[1-9][0-9]*$/.test(value) && BigInt(value) <= maxLong)
        || BigInt(minimum) > BigInt(recommended)) throw new Error("양의 Long 범위에서 최소 버전 ≤ 권장 버전으로 입력해주세요.");
    if (!await confirmChange(`최소 버전: ${config.minAppVersion} → ${minimum}\n권장 버전: ${config.recommendAppVersion} → ${recommended}`,
      BigInt(minimum) > BigInt(config.minAppVersion ?? 0) ? "최소 버전 상승: 낮은 버전 앱에 즉시 업데이트 요구가 반영됩니다." : "설정은 저장 즉시 앱의 /intro 응답에 반영됩니다.")) return;
    // 검증한 decimal 문자열을 JSON number로 전송한다(Number 변환으로 정밀도를 잃지 않는다).
    await api("/admin/api/app-config", writeOptions("PUT", `{"minAppVersion":${minimum},"recommendAppVersion":${recommended}}`));
    const intro = await api("/api/v1/intro");
    if (intro.minAppVersion !== minimum || intro.recommendAppVersion !== recommended) {
      throw new Error("저장은 완료됐지만 /intro 값이 다릅니다. 다른 운영자의 변경 여부를 확인해주세요.");
    }
    await loadConfig(); status("저장 완료. 공개 /api/v1/intro에서도 같은 최소·권장 버전을 확인했습니다.");
  } catch (error) { status(`${error.message}\n저장 결과가 불확실하면 새로고침하여 현재 값을 확인하세요.`, true); }
  finally { $("config-fields").disabled = false; }
});

const SUBJECT_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

$("credit-push-form").addEventListener("submit", async event => {
  event.preventDefault(); $("credit-push-fields").disabled = true;
  try {
    const subjectIds = [...new Set($("credit-push-subjects").value.split(/\s+/).map(value => value.toLowerCase()).filter(Boolean))];
    if (!subjectIds.length) throw new Error("subject ID를 입력해주세요.");
    const invalid = subjectIds.filter(id => !SUBJECT_ID.test(id));
    if (invalid.length) throw new Error(`subject ID 형식이 아닙니다: ${invalid.join(", ")}`);
    if (!await confirmChange(`크레딧 보상 지급 알림 · ${subjectIds.length}명\n${subjectIds.join("\n")}`,
      "확인하면 즉시 발송되고 취소할 수 없습니다. 크레딧 지급을 먼저 마쳤는지, 지금이 낮 시간인지 확인하세요.")) return;
    const outcome = await api("/admin/api/push/credit-compensation", writeOptions("POST", JSON.stringify({subjectIds})));
    const lines = [
      ["FCM 수락", outcome.acceptedSubjectIds], ["FCM 거절", outcome.failedSubjectIds],
      ["등록 기기 없음", outcome.noDeviceSubjectIds], ["알림 꺼짐·설정 없음", outcome.pushDisabledSubjectIds]
    ].map(([label, ids]) => `${label} ${ids.length}명${ids.length ? `: ${ids.join(", ")}` : ""}`);
    const complete = outcome.acceptedSubjectIds.length === outcome.requestedSubjects;
    status(`발송 ${complete ? "완료" : "일부 실패"}: 요청 ${outcome.requestedSubjects}명 · 기기 ${outcome.targets}대 중 수락 ${outcome.accepted}대\n${lines.join("\n")}\nFCM 수락은 기기 표시 보장이 아닙니다(기기 알림 설정·앱 실행 중 수신).`, !complete);
    $("credit-push-form").reset();
  } catch (error) { status(`${error.message}\n통신 오류였다면 서버 로그로 발송 여부를 확인한 뒤 재시도하세요. 자동 재시도하지 않습니다.`, true); }
  finally { $("credit-push-fields").disabled = false; }
});

(async () => {
  try {
    bootstrap = await api("/admin/api/csrf");
    document.body.dataset.environment = bootstrap.environment;
    $("environment").textContent = bootstrap.environment.toUpperCase();
    $("credit-push-fields").disabled = false;
    // 한 도메인의 조회 실패가 다른 도메인의 정상 기능을 숨기지 않도록 각각 활성화한다.
    const results = await Promise.allSettled([
      loadTerms().then(() => $("term-fields").disabled = false),
      loadNotices().then(() => $("notice-fields").disabled = false),
      loadInquiries().then(() => $("inquiry-fields").disabled = false),
      loadConfig().then(() => $("config-fields").disabled = false)
    ]);
    const failures = results.filter(result => result.status === "rejected");
    if (failures.length) throw new Error(failures.map(result => result.reason.message).join("\n"));
    status("연결되었습니다. 변경할 환경과 현재 값을 확인해주세요.");
  } catch (error) { status(error.message, true); }
})();
