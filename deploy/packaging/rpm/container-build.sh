#!/usr/bin/env bash
# rockylinux:9 컨테이너 안에서 오프라인 번들을 마무리한다(작업 OP1 T1·T2). build-bundle.sh가 docker run으로 부른다.
#
#   /work/packaging  deploy/packaging (읽기 전용)
#   /work/stage      build-bundle.sh가 만든 산출물(Go 바이너리·jar·콘솔·schema·deploy/install). 읽기만 한다
#   /work/cache      내려받은 JDK를 다시 쓰는 캐시(선택)
#   /work/out        번들 디렉터리와 tar가 나오는 곳
#   환경 변수 CLIPS_VERSION, CLIPS_RELEASE
#
# 순서가 중요하다: 3rd-party RPM과 OS 의존성을 **빌드 도구를 깔기 전에** 내려받는다. dnf는 이미 깔린 패키지를 내려받지 않으므로,
# 빌드 도구(rpm-build 등)를 먼저 깔면 그 의존성이 번들에서 빠져 최소 설치 OS에서 설치가 막힌다.
set -euo pipefail

# shellcheck source=deploy/packaging/versions.env
. /work/packaging/versions.env
: "${CLIPS_VERSION:?}" "${CLIPS_RELEASE:?}"

readonly NAME="clips-bundle-${CLIPS_VERSION}-${CLIPS_RELEASE}.x86_64"
# 번들은 컨테이너 파일 시스템에서 조립하고 tar만 /work/out에 쓴다(바인드 마운트보다 빠르고 권한이 흐트러지지 않는다).
readonly BUNDLE="/tmp/out/$NAME"
readonly REPO="$BUNDLE/repo"

log() { printf '[container-build] %s\n' "$*"; }
# 어느 명령에서 멈췄는지 남긴다(set -e는 말없이 끝난다).
trap 'log "실패: 줄 $LINENO: $BASH_COMMAND (종료 코드 $?)"' ERR

rm -rf /tmp/out "/work/out/$NAME.tar"
mkdir -p "$REPO"

# --- 1. 3rd-party 저장소(GPG 검사 켬) ---------------------------------------------------------------------------
# ClickHouse RPM은 패키지마다 서명하지 않고 저장소 메타데이터(repomd.xml)에 서명한다. 메타데이터 서명을 검사하면(repo_gpgcheck)
# 그 안의 패키지 체크섬으로 내려받은 파일이 검사된다. PGDG는 패키지마다 서명한다(dnf 기본 gpgcheck).
cat >/etc/yum.repos.d/clickhouse.repo <<EOF
[clickhouse-stable]
name=ClickHouse stable
baseurl=${CLICKHOUSE_REPO}
gpgcheck=0
repo_gpgcheck=1
gpgkey=${CLICKHOUSE_REPO}repodata/repomd.xml.key
enabled=1
EOF
dnf -y -q install "$POSTGRES_REPO_RPM"
# 배포판 AppStream의 postgresql 모듈이 PGDG 패키지를 가리지 않게 끈다(PGDG 설치 안내와 같다).
dnf -y -q module disable postgresql

# --- 2. 내려받기: 3rd-party(버전 고정) + 우리 RPM이 요구하는 OS 패키지 ------------------------------------------------
CH="${CLICKHOUSE_VERSION}-${CLICKHOUSE_RPM_RELEASE}"
PG="${POSTGRES_VERSION}-${POSTGRES_RPM_RELEASE}"
log "3rd-party RPM 내려받기: ClickHouse $CH, PostgreSQL $PG"
# 내려받은 곳(/tmp/dl)에서 바로 복사한다 — dnf는 다음 트랜잭션이 끝나면 내려받은 패키지를 캐시 정리로 지운다(downloaddir도).
dnf -y -q install --downloadonly --downloaddir=/tmp/dl --setopt=install_weak_deps=False \
  "clickhouse-server-$CH" "clickhouse-client-$CH" "clickhouse-common-static-$CH" \
  "postgresql${POSTGRES_MAJOR}-server-$PG" "postgresql${POSTGRES_MAJOR}-$PG" "postgresql${POSTGRES_MAJOR}-libs-$PG" \
  shadow-utils iproute gnupg2 python3 /usr/bin/curl /usr/bin/cpio /usr/bin/flock
cp /tmp/dl/*.rpm "$REPO/"

# --- 3. 빌드 도구 -----------------------------------------------------------------------------------------------
dnf -y -q install rpm-build createrepo_c tar gzip findutils cpio

# --- 3b. 산출물을 컨테이너 파일 시스템으로 복사하고 권한을 고른다 ------------------------------------------------
# 호스트가 Windows면 바인드 마운트의 권한·소유가 의미 없다(전부 0777 등). RPM에 들어갈 권한을 여기서 정한다.
rm -rf /tmp/stage
cp -r /work/stage /tmp/stage
find /tmp/stage -type d -exec chmod 0755 {} +
find /tmp/stage -type f -exec chmod 0644 {} +
chmod 0755 /tmp/stage/ingest/bin/* /tmp/stage/forwarder/bin/* /tmp/stage/tools/bin/* \
  /tmp/stage/deploy/clips-install /tmp/stage/deploy/clips-ctl /tmp/stage/deploy/clips-upgrade /tmp/stage/deploy/clips-backup

# --- 4. jlink 런타임(server·realtime이 같이 쓴다) ----------------------------------------------------------------
jdk_tar="/work/cache/corretto-${CORRETTO_VERSION}.tar.gz"
mkdir -p /work/cache
if [ ! -f "$jdk_tar" ] || ! echo "$CORRETTO_SHA256  $jdk_tar" | sha256sum --quiet -c; then
  log "JDK 내려받기: Corretto $CORRETTO_VERSION"
  curl -fsSL --retry 3 -o "$jdk_tar.part" \
    "https://corretto.aws/downloads/resources/${CORRETTO_VERSION}/amazon-corretto-${CORRETTO_VERSION}-linux-x64.tar.gz"
  mv "$jdk_tar.part" "$jdk_tar"
fi
echo "$CORRETTO_SHA256  $jdk_tar" | sha256sum --quiet -c || { log "JDK 체크섬이 맞지 않다"; exit 1; }
rm -rf /tmp/jdk && mkdir -p /tmp/jdk
tar -xzf "$jdk_tar" -C /tmp/jdk --strip-components=1
# 필요한 모듈은 jar에서 계산한다(jdeps). 손으로 적은 목록은 의존성이 늘 때 조용히 깨진다.
# server와 realtime이 같은 jar(같은 이름)를 함께 가진다 — 두 번 넘기면 jdeps가 split package로 본다. 한 디렉터리에 한 번씩 모은다.
# --module-path로 준다: 모듈 jar(예: fastexcel)가 module-info로 요구하는 다른 jar(opczip)를 클래스 경로로는 찾지 못한다.
rm -rf /tmp/alljars && mkdir /tmp/alljars
cp /tmp/stage/server/lib/*.jar /tmp/alljars/
cp -n /tmp/stage/realtime/lib/*.jar /tmp/alljars/
# 경고는 표준 오류로 간다. 모듈 목록은 마지막 줄 하나다.
modules="$(/tmp/jdk/bin/jdeps --ignore-missing-deps --multi-release 25 --print-module-deps \
  --module-path /tmp/alljars /tmp/alljars/*.jar | tail -n 1)"
[[ "$modules" =~ ^[a-z][a-z0-9.,]*$ ]] || { log "jdeps 결과를 읽을 수 없다: $modules"; exit 1; }
# jdeps가 리플렉션·서비스 로더로만 쓰는 모듈을 못 본다: TLS 타원곡선·DNS(JNDI)·지역 데이터·JMX(진단).
modules="$(printf '%s' "$modules,jdk.crypto.ec,jdk.naming.dns,jdk.localedata,jdk.management,jdk.zipfs" \
  | tr ',' '\n' | sort -u | paste -sd,)"
log "jlink 모듈: $modules"
/tmp/jdk/bin/jlink --add-modules "$modules" --strip-debug --no-man-pages --no-header-files \
  --compress=zip-6 --output /tmp/stage/runtime
/tmp/stage/runtime/bin/java -version 2>&1 | head -1

# --- 5. 우리 RPM ------------------------------------------------------------------------------------------------
log "RPM 만들기: $CLIPS_VERSION-$CLIPS_RELEASE"
rpmbuild -bb --quiet /work/packaging/rpm/clips.spec \
  --define "_topdir /tmp/rpmbuild" --define "stagedir /tmp/stage" \
  --define "clips_version $CLIPS_VERSION" --define "clips_release $CLIPS_RELEASE"
find /tmp/rpmbuild/RPMS -name '*.rpm' -exec cp {} "$REPO/" \;

createrepo_c --quiet "$REPO"

# --- 6. 번들 머리 파일·SBOM·체크섬 -------------------------------------------------------------------------------
install -m 0755 /tmp/stage/deploy/clips-install "$BUNDLE/clips-install"
printf '%s-%s\n' "$CLIPS_VERSION" "$CLIPS_RELEASE" >"$BUNDLE/VERSION"
# 올릴 수 있는 지금 판 무늬(clips-upgrade 사전 점검, operations.md §4.5 1단계). versions.env UPGRADE_FROM(공백으로 나눈 glob).
# shellcheck disable=SC2086 # 무늬마다 한 줄 — 나누기가 목적이다. 무늬를 펼치지 않게 set -f.
(set -f; printf '%s\n' ${UPGRADE_FROM:?} >"$BUNDLE/UPGRADE_FROM")
cat >"$BUNDLE/README.txt" <<EOF
clips 오프라인 설치 번들 ${CLIPS_VERSION}-${CLIPS_RELEASE} (RHEL 9 계열, x86_64)

  sudo ./clips-install                    # 서명된 번들: --trusted-key <공개 키>
  sudo ./clips-install --allow-unsigned   # 서명 없는 개발·시험 번들

인터넷이 필요 없다. 끝나면 콘솔 주소와 1회용 비밀번호 파일 경로를 알려 준다.
EOF
python3 -I /work/packaging/rpm/sbom.py "$REPO" /tmp/stage "$CLIPS_VERSION-$CLIPS_RELEASE" >"$BUNDLE/sbom.spdx.json"
(cd "$BUNDLE" && find . -type f ! -name SHA256SUMS ! -name SHA256SUMS.asc -printf '%P\n' | LC_ALL=C sort \
  | xargs -d '\n' sha256sum >/tmp/SHA256SUMS)
# 목록을 번들 밖에서 만든 뒤 옮긴다 — 만드는 중인 SHA256SUMS 자신이 목록에 끼지 않게.
mv /tmp/SHA256SUMS "$BUNDLE/SHA256SUMS"

tar -C /tmp/out -cf "/work/out/$NAME.tar" "$NAME"
log "번들: out/$NAME.tar ($(du -h "/work/out/$NAME.tar" | cut -f1)), RPM $(find "$REPO" -name '*.rpm' | wc -l)개"
