#!/usr/bin/env bash
set -euo pipefail

# Jenkins 调用：
# CENTER_SERVER_URL=http://127.0.0.1:3200 \
# APPLICATION_ID=com.test.app \
# ENVIRONMENT=online \
# BUILD_TYPE=release \
# VERSION_NAME=1.0.27 \
# VERSION_CODE=1027 \
# BUILD_NAME="$BuildName" \
# GIT_BRANCH="$GIT_BRANCH" \
# ./script/upload-mapping-to-center.sh ./app/release/mapping.txt

mapping_file="${1:-}"
if [ -z "$mapping_file" ] || [ ! -f "$mapping_file" ]; then
  echo "用法: $0 /path/to/mapping.txt" >&2
  exit 2
fi

center_server_url="${CENTER_SERVER_URL:-http://127.0.0.1:3200}"
center_server_token="${CENTER_SERVER_TOKEN:-}"
application_id="${APPLICATION_ID:-}"
environment_name="${ENVIRONMENT:-}"
build_type="${BUILD_TYPE:-release}"
version_name="${VERSION_NAME:-}"
version_code="${VERSION_CODE:-}"
build_name="${BUILD_NAME:-}"
git_branch="${GIT_BRANCH:-}"

r8_map_id="$(sed -n 's/^#[[:space:]]*pg_map_id:[[:space:]]*//p' "$mapping_file" | head -n 1 | tr -d '[:space:]')"
if [ -z "$r8_map_id" ]; then
  echo "mapping 文件中没有找到 pg_map_id: $mapping_file" >&2
  exit 1
fi

if [ -z "$application_id" ] || [ -z "$environment_name" ]; then
  echo "APPLICATION_ID 和 ENVIRONMENT 必须设置" >&2
  exit 2
fi

mapping_sha256="$(shasum -a 256 "$mapping_file" | awk '{print $1}')"
curl_args=(
  --fail --silent --show-error --retry 3
  -X POST
  -F "mapping=@${mapping_file};type=text/plain"
  -F "r8MapId=${r8_map_id}"
  -F "mappingSha256=${mapping_sha256}"
  -F "applicationId=${application_id}"
  -F "environment=${environment_name}"
  -F "buildType=${build_type}"
  -F "versionName=${version_name}"
  -F "versionCode=${version_code}"
  -F "buildName=${build_name}"
  -F "gitBranch=${git_branch}"
)

if [ -n "$center_server_token" ]; then
  curl_args+=( -H "Authorization: Bearer ${center_server_token}" )
fi

echo "上传 Mapping: mapId=${r8_map_id}, environment=${environment_name}, version=${version_name:-unknown}"
curl "${curl_args[@]}" "${center_server_url%/}/api/mappings/upload"
echo
echo "Mapping 上传成功: ${r8_map_id}"
