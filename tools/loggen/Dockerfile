# loggen 이미지 (작업 B3). 빌드 맥락은 저장소 루트다:
#
#   docker build -f tools/loggen/Dockerfile -t loggen:dev .
#   docker run --rm -p 8090:8090 -v loggen-data:/data loggen:dev
#
# 실행 이미지는 gcr.io/distroless/static-debian12:nonroot (UID 65532, 셸 없음, 약 2 MB).
# 라이선스: distroless 프로젝트는 Apache-2.0. 이미지 안의 Debian 패키지는 각자의 라이선스를 따른다
# (base-files GPL, ca-certificates MPL-2.0·GPL, tzdata 공개 도메인, netbase GPL). 빌드 단계 이미지
# (node: MIT, golang: BSD-3-Clause)는 결과 이미지에 들어가지 않는다.
#
# 컨테이너 안에서는 루프백으로 들으면 밖에서 닿을 수 없어 0.0.0.0으로 듣는다. 그래서 TLS가 기본으로
# 켜진다(자체 서명 인증서를 /data/tls에 만들어 다시 쓴다). 접근 토큰은 시작 로그에 한 번 찍히거나
# LOADGEN_TOKEN·--token-file로 준다. 보낼 대상은 --allow-target으로 연다(없으면 컨테이너의 루프백만).

FROM node:22-alpine AS web
WORKDIR /src/web
COPY web/ ./
RUN npx -y pnpm@12.23.0 install --frozen-lockfile \
 && npx -y pnpm@12.23.0 --filter loadgen-ui run build

FROM golang:1.27.4-alpine AS build
ARG VERSION=dev
WORKDIR /src
COPY tools/ tools/
COPY journal/go/ journal/go/
COPY schema/log-schema.json tools/internal/assets/schema/
COPY schema/dictionaries/ tools/internal/assets/schema/dictionaries/
COPY --from=web /src/web/apps/loadgen-ui/dist/ tools/internal/assets/ui/
RUN cd tools && GOWORK=off CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -X main.version=${VERSION}" -o /out/loggen ./loggen \
 && mkdir -p /out/data

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/loggen /loggen
COPY --from=build --chown=65532:65532 /out/data /data
ENV LOADGEN_DATA_DIR=/data
VOLUME ["/data"]
EXPOSE 8090
USER nonroot:nonroot
ENTRYPOINT ["/loggen"]
CMD ["serve", "--listen", "0.0.0.0:8090", "--data-dir", "/data"]
