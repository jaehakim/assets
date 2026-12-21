#!/usr/bin/env bash
# 작업 PC에서 실행: 현재 커밋을 서버로 전송 후 서버에서 local-deploy.sh 실행.
# 사용: deploy/k3s/remote-deploy.sh [ssh-target]   (기본 ejudev@10.0.0.58)
set -euo pipefail
TARGET="${1:-ejudev@10.0.0.58}"
cd "$(git rev-parse --show-toplevel)"
SHA="$(git rev-parse --short HEAD)"
git archive HEAD | ssh "$TARGET" "rm -rf ~/itassets && mkdir ~/itassets && tar -x -C ~/itassets"
ssh -t "$TARGET" "cd ~/itassets && GIT_SHA=$SHA bash deploy/k3s/local-deploy.sh $SHA"
