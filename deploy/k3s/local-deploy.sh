#!/usr/bin/env bash
# 서버(k3s 노드)에서 실행: 소스 빌드(buildah) → k3s 이미지 반입 → Secret 보장 → kubectl apply -k → 롤아웃 확인.
# 사용: deploy/k3s/local-deploy.sh [git-sha]   (저장소 루트 어디서 실행해도 됨)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
TAG="${1:-${DEPLOY_TAG:-$(date +%Y%m%d%H%M%S)}}"
SHA="${GIT_SHA:-$TAG}"
NS=assetflow
K="sudo k3s kubectl"
CRED="${CRED_FILE:-$HOME/itassets-credentials.txt}"

for c in backend frontend; do
  echo "== build $c:$TAG"
  sudo buildah bud --platform linux/amd64 -t "localhost/itassets-$c:$TAG" "$ROOT/$c"
  tar_f="$(sudo mktemp /tmp/itassets-$c.XXXXXX.tar)"
  sudo rm -f "$tar_f"
  sudo buildah push "localhost/itassets-$c:$TAG" "docker-archive:$tar_f:localhost/itassets-$c:$TAG"
  sudo k3s ctr images import "$tar_f" >/dev/null
  sudo rm -f "$tar_f"
done

$K create namespace $NS --dry-run=client -o yaml | $K apply -f - >/dev/null
if ! $K -n $NS get secret assetflow-secrets >/dev/null 2>&1; then
  echo "== create secrets (최초 1회)"
  r(){ head -c 48 /dev/urandom | base64 | tr -dc A-Za-z0-9 | head -c 40; }
  DB=$(r); RT=$(r); UT=$(r); AP=$(r)
  ( umask 077; printf 'DB_PASSWORD=%s\nAGENT_REGISTRATION_TOKEN=%s\nAGENT_UPDATE_TOKEN=%s\nADMIN_USERNAME=admin\nADMIN_PASSWORD=%s\n' "$DB" "$RT" "$UT" "$AP" > "$CRED" )
  $K -n $NS create secret generic assetflow-secrets \
    --from-literal=DB_PASSWORD="$DB" --from-literal=POSTGRES_PASSWORD="$DB" \
    --from-literal=AGENT_REGISTRATION_TOKEN="$RT" --from-literal=AGENT_UPDATE_TOKEN="$UT" \
    --from-literal=ADMIN_USERNAME=admin --from-literal=ADMIN_PASSWORD="$AP" \
    --from-literal=SOFTWARE_POLICY_API_KEY= >/dev/null
  echo "   자격 증명 저장: $CRED"
fi

# 추적 파일을 수정하지 않도록 임시 복사본에서 태그 주입
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
cp -r "$ROOT/deploy/k3s/." "$WORK/"
# 숫자만으로 된 SHA(예: 1275204)·1e5 같은 값이 YAML 숫자로 해석되어 apply 가 실패하므로 따옴표로 감싼다
sed -i "s/newTag: .*/newTag: \"$TAG\"/; s|value: set-by-ci|value: \"$SHA\"|" "$WORK/kustomization.yaml"
echo "== apply"
$K apply -k "$WORK"
$K -n $NS rollout status statefulset/postgres --timeout=3m
$K -n $NS rollout status deployment/backend --timeout=5m
$K -n $NS rollout status deployment/frontend --timeout=3m
$K -n $NS get pods
curl -fsS http://127.0.0.1:30080/api/v1/health && echo
