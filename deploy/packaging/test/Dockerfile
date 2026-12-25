# 설치 시험용 장비 흉내: rockylinux:9 + systemd(PID 1). 우리 패키지·DB는 넣지 않는다 — 번들에서 깔리는지 보는 것이 시험이다.
# systemd·procps·hostname은 실제 RHEL 9 최소 설치에 늘 있다(컨테이너 이미지에만 없다).
FROM rockylinux:9
RUN dnf -y -q install systemd procps-ng hostname && dnf clean all \
 && systemctl mask systemd-logind.service getty.target console-getty.service
STOPSIGNAL SIGRTMIN+3
CMD ["/usr/sbin/init"]
