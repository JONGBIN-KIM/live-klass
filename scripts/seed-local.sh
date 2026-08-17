#!/usr/bin/env bash

set -Eeuo pipefail

BASE_URL="${BASE_URL:-http://127.0.0.1:8080}"
BASE_URL="${BASE_URL%/}"
readonly BASE_URL
readonly CREATOR_ID="${CREATOR_ID:-1001}"
readonly CURL_BIN="${CURL_BIN:-curl}"
readonly STARTS_AT="2026-01-01T00:00:00Z"
readonly ENDS_AT="2035-12-31T23:59:59Z"

tmp_dir="$(mktemp -d "${TMPDIR:-/tmp}/liveklass-seed.XXXXXX")"
readonly response_headers="${tmp_dir}/headers"
readonly response_body="${tmp_dir}/body"

cleanup() {
  if [[ -d "${tmp_dir}" && "${tmp_dir}" == */liveklass-seed.* ]]; then
    rm -rf -- "${tmp_dir}"
  fi
}
trap cleanup EXIT

fail_response() {
  local operation="$1"
  local status="$2"

  printf 'seed failed: %s returned HTTP %s\n' "${operation}" "${status}" >&2
  if [[ -s "${response_body}" ]]; then
    sed 's/^/  /' "${response_body}" >&2
    printf '\n' >&2
  fi
  exit 1
}

json_escape() {
  local value="$1"
  value="${value//\\/\\\\}"
  value="${value//\"/\\\"}"
  value="${value//$'\n'/\\n}"
  value="${value//$'\r'/\\r}"
  value="${value//$'\t'/\\t}"
  printf '%s' "${value}"
}

wait_for_application() {
  local attempt
  for attempt in {1..30}; do
    if "${CURL_BIN}" --silent --show-error --fail \
      --connect-timeout 2 --max-time 5 \
      "${BASE_URL}/actuator/health" >/dev/null 2>&1; then
      return
    fi
    sleep 1
  done

  printf 'seed failed: application health did not become available at %s\n' \
    "${BASE_URL}" >&2
  exit 1
}

create_course() {
  local idempotency_key="$1"
  local title="$2"
  local description="$3"
  local amount="$4"
  local currency="$5"
  local capacity="$6"
  local payload
  local status
  local location
  local class_id

  printf -v payload \
    '{"title":"%s","description":"%s","price":{"amount":"%s","currency":"%s"},"capacity":%s,"startsAt":"%s","endsAt":"%s"}' \
    "$(json_escape "${title}")" \
    "$(json_escape "${description}")" \
    "${amount}" \
    "${currency}" \
    "${capacity}" \
    "${STARTS_AT}" \
    "${ENDS_AT}"

  status="$("${CURL_BIN}" --silent --show-error \
    --connect-timeout 3 --max-time 15 \
    --dump-header "${response_headers}" \
    --output "${response_body}" \
    --write-out '%{http_code}' \
    --request POST "${BASE_URL}/api/v1/classes" \
    --header 'Content-Type: application/json' \
    --header "X-User-Id: ${CREATOR_ID}" \
    --header "Idempotency-Key: ${idempotency_key}" \
    --data-binary "${payload}")"

  case "${status}" in
    200|201) ;;
    *) fail_response "create ${title}" "${status}" ;;
  esac

  location="$(awk '
    tolower($1) == "location:" {
      gsub(/\r/, "", $2)
      value = $2
    }
    END { print value }
  ' "${response_headers}")"
  class_id="${location##*/}"
  if [[ ! "${class_id}" =~ ^[1-9][0-9]*$ ]]; then
    printf 'seed failed: create %s returned no valid Location header\n' \
      "${title}" >&2
    exit 1
  fi

  printf 'created/opening %-52s id=%s (HTTP %s)\n' \
    "${title}" "${class_id}" "${status}" >&2
  printf '%s' "${class_id}"
}

open_course() {
  local class_id="$1"
  local title="$2"
  local status

  status="$("${CURL_BIN}" --silent --show-error \
    --connect-timeout 3 --max-time 15 \
    --output "${response_body}" \
    --write-out '%{http_code}' \
    --request POST "${BASE_URL}/api/v1/classes/${class_id}/open" \
    --header "X-User-Id: ${CREATOR_ID}")"
  if [[ "${status}" != "200" ]]; then
    fail_response "open ${title}" "${status}"
  fi
}

seed_open_course() {
  local class_id
  class_id="$(create_course "$@")"
  open_course "${class_id}" "$2"
  printf '%s' "${class_id}"
}

activate_waiting_room() {
  local class_id="$1"
  local status

  status="$("${CURL_BIN}" --silent --show-error \
    --connect-timeout 3 --max-time 15 \
    --output "${response_body}" \
    --write-out '%{http_code}' \
    --request PUT "${BASE_URL}/api/v1/admin/waiting-rooms/${class_id}" \
    --header 'Content-Type: application/json' \
    --header "X-User-Id: ${CREATOR_ID}" \
    --data-binary '{"overrideMode":"FORCE_ON","admissionRatePerSecond":2,"burstCapacity":2,"reentryWindowSeconds":30}')"
  if [[ "${status}" != "200" ]]; then
    fail_response "activate waiting room for class ${class_id}" "${status}"
  fi
}

command -v "${CURL_BIN}" >/dev/null 2>&1 || {
  printf 'seed failed: curl executable was not found: %s\n' "${CURL_BIN}" >&2
  exit 1
}

wait_for_application

readonly source_notice='LiveKlass 공개 판매 페이지를 참고한 로컬 시연용 데이터입니다. 가격 기준일 2026-08-17. 이미지와 상세 판매 문구는 복제하지 않았습니다. 원문:'

FREE_EBOOK_CLASS_ID="$(seed_open_course \
  'liveklass-demo-free-ebook-v1' \
  '[DEMO] 하니원장 반영구 전자책 - 무료본' \
  "${source_notice} https://haneypd.liveklass.com/classes/272348" \
  '0' 'KRW' '1000')"

HOT_CLASS_ID="$(seed_open_course \
  'liveklass-demo-hairstroke-v1' \
  '[DEMO] 하니원장의 초고퀄 헤어스트록' \
  "${source_notice} https://haneypd.liveklass.com/classes/208500" \
  '490000' 'KRW' '400')"

GLOBAL_FREE_CLASS_ID="$(seed_open_course \
  'liveklass-demo-global-pmu-v1' \
  '[DEMO] The Korean Lip PMU Method - Global Artists' \
  "${source_notice} https://haneypd.liveklass.com/classes/270885" \
  '0' 'KRW' '500')"

BABY_LIP_CLASS_ID="$(seed_open_course \
  'liveklass-demo-baby-lip-v1' \
  '[DEMO] 하니원장의 베이비립' \
  "${source_notice} https://haneypd.liveklass.com/classes/233685" \
  '490000' 'KRW' '200')"

PAID_EBOOK_CLASS_ID="$(seed_open_course \
  'liveklass-demo-paid-ebook-v1' \
  '[DEMO] 하니원장 반영구 전자책' \
  "${source_notice} https://haneypd.liveklass.com/classes/223705" \
  '139000' 'KRW' '100')"

USD_CLASS_ID="$(seed_open_course \
  'liveklass-demo-global-usd-v1' \
  '[DEMO] Global Creator Launch Workshop' \
  'DECIMAL(19,2)와 ISO 통화 경계를 확인하기 위한 로컬 가상 상품입니다. 실제 LiveKlass 판매 상품이나 가격이 아닙니다.' \
  '49.99' 'USD' '50')"

activate_waiting_room "${HOT_CLASS_ID}"
printf 'waiting room FORCE_ON: class=%s, rate=2/s, burst=2, reentry=30s\n' \
  "${HOT_CLASS_ID}" >&2

printf '%s\n' \
  "FREE_CLASS_ID=${FREE_EBOOK_CLASS_ID}" \
  "PAID_CLASS_ID=${PAID_EBOOK_CLASS_ID}" \
  "HOT_CLASS_ID=${HOT_CLASS_ID}" \
  "GLOBAL_FREE_CLASS_ID=${GLOBAL_FREE_CLASS_ID}" \
  "BABY_LIP_CLASS_ID=${BABY_LIP_CLASS_ID}" \
  "USD_CLASS_ID=${USD_CLASS_ID}"
