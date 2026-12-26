# 우리 RPM 여섯 개(docs/spec/operations.md §4.1 OP-R2). container-build.sh가 rockylinux:9 안에서 rpmbuild로 만든다.
# 빌드는 여기서 하지 않는다 — build-bundle.sh가 만든 산출물(stagedir)을 판 디렉터리에 놓기만 한다.
#
#   rpmbuild -bb clips.spec --define "stagedir <dir>" --define "clips_version 0.1.0" --define "clips_release 1"
#
# 판 파일은 /opt/clips/releases/<판>/ 아래(§4.2). systemd 단위는 /opt/clips/current를 가리키고, current 링크는 RPM이 아니라
# clips-install(처음)·clips-upgrade(OP2)가 다룬다 — 판 바꾸기를 백업·건강 확인과 묶기 위해서다.
#
# 판 나란히 두기(OP2, lead 결정 2026-12-25 "서비스별 RPM 유지"): 판 RPM(server·ingest·realtime·forwarder·tools)은 파일이 모두
# releases/<판> 아래라 판끼리 부딪치지 않는다. clips-upgrade가 `rpm -i`로 새 판을 옛 판 옆에 깔고(RPM 데이터베이스에도 판마다 따로 있다)
# 옛 판 2개까지 남긴다. 그래서 판 RPM은 clips-deploy의 **판을 묶지 않는다**(Requires: clips-deploy) — clips-deploy는 한 판만 두고
# 옛 판도 띄울 수 있어야 한다(README §4). 판 사이에 같은 경로를 갖는 파일(/usr/bin/journal-cli 등)은 clips-deploy에만 둔다.

%global rel_dir /opt/clips/releases/%{clips_version}-%{clips_release}
%global share_dir /usr/share/clips-deploy
# systemd-rpm-macros가 없는 빌드 컨테이너에서도 같은 자리(RHEL 9 기본)가 되게.
%{!?_unitdir:%global _unitdir /usr/lib/systemd/system}
# Go 바이너리(-trimpath -s -w)와 jlink 런타임은 이미 줄였다. 디버그 패키지·strip·파이썬 바이트컴파일을 하지 않는다.
%global debug_package %{nil}
%global __os_install_post %{nil}
# Go·jlink 바이너리에는 build-id가 없다(디버그 패키지를 만들지 않으므로 필요 없다).
%global _build_id_links none
# /opt 아래 라이브러리(jlink 런타임의 libjvm.so 등)가 RPM 의존성 표에 나가지 않게 한다 — 시스템 Java와 얽히지 않게.
%global __provides_exclude_from ^/opt/clips/.*$
%global __requires_exclude_from ^/opt/clips/.*$

Name:           clips
Version:        %{clips_version}
Release:        %{clips_release}
Summary:        clips appliance packages
License:        Proprietary
URL:            https://example.invalid/clips
BuildArch:      x86_64

%description
clips 어플라이언스 패키지 묶음. 실제 RPM은 하위 패키지다.

# --------------------------------------------------------------------------------------------------------------
%package -n clips-deploy
Summary:        clips install/control commands, account, directories, systemd units, profiles
BuildArch:      noarch
Requires:       systemd
Requires:       /usr/sbin/useradd
Requires:       /usr/bin/python3
Requires:       /usr/bin/curl
Requires:       /usr/sbin/ss
Requires:       /usr/bin/gpgv
# clips-upgrade: 새 판 RPM에서 ClickHouse DDL을 꺼내 추가형인지 본다(rpm2cpio는 rpm에, cpio는 따로), 잠금(flock).
Requires:       /usr/bin/cpio
Requires:       /usr/bin/flock
Requires(pre):  /usr/sbin/useradd

%description -n clips-deploy
clips-install, clips-upgrade, clips-backup, clips-ctl, 실행 계정 clips, /etc/clips·/var/lib/clips 디렉터리, clips.target과 서비스 단위,
Journal 전용 tmpfs 마운트 단위, 프로세스별 로그 상한(journald 이름 공간), 프로파일(S/M/L) 기본값.

%package -n clips-server
Summary:        clips server (API, console static files, jlink Java runtime)
Requires:       clips-deploy
Requires:       glibc
Requires:       zlib

%description -n clips-server
server jar 묶음, jlink로 줄인 Java 25 런타임(realtime과 함께 쓴다), 콘솔 정적 파일.

%package -n clips-ingest
Summary:        clips ingest (receive, parse, Journal writer)
Requires:       clips-deploy

%description -n clips-ingest
ingest(Go)와 콘텐츠 팩(schema: 파서 정의·매핑·ClickHouse DDL).

%package -n clips-realtime
Summary:        clips realtime rule engine
Requires:       clips-deploy
# Java 런타임은 clips-server의 것을 같이 쓴다(operations.md §4.1).
Requires:       clips-server = %{version}-%{release}

%description -n clips-realtime
realtime jar 묶음.

%package -n clips-forwarder
Summary:        clips forwarder (send logs to external systems)
Requires:       clips-deploy

%description -n clips-forwarder
forwarder(Go).

%package -n clips-tools
Summary:        clips diagnostic tools (journal-cli)

%description -n clips-tools
진단 도구(판 디렉터리의 bin). /usr/bin/journal-cli 링크는 판마다 겹치지 않게 clips-deploy가 current로 둔다.

# --------------------------------------------------------------------------------------------------------------
%install
rm -rf %{buildroot}
s=%{stagedir}

install -d %{buildroot}%{rel_dir}
cp -a "$s/runtime" "$s/server" "$s/console" "$s/realtime" "$s/ingest" "$s/forwarder" "$s/tools" "$s/schema" \
  %{buildroot}%{rel_dir}/
# 판 이름(server 시스템 정보 platform.system.version_file이 읽는다 — current/VERSION).
printf '%s-%s\n' "%{clips_version}" "%{clips_release}" >%{buildroot}%{rel_dir}/VERSION

install -d %{buildroot}/usr/sbin %{buildroot}%{share_dir} %{buildroot}%{_unitdir}
install -m 0755 "$s/deploy/clips-install" "$s/deploy/clips-ctl" "$s/deploy/clips-upgrade" "$s/deploy/clips-backup" \
  %{buildroot}/usr/sbin/
install -m 0644 "$s/deploy/lib.sh" "$s/deploy/journal-json.py" "$s/deploy/upgrade-helper.py" %{buildroot}%{share_dir}/
cp -a "$s/deploy/profiles" "$s/deploy/templates" "$s/deploy/clickhouse" "$s/deploy/upgrade" %{buildroot}%{share_dir}/
install -m 0644 "$s"/deploy/systemd/* %{buildroot}%{_unitdir}/
# 로그 상한(T7): 우리 서비스마다 journald 이름 공간 설정 하나(단위의 LogNamespace=와 같은 이름).
for unit in clips-server clips-ingest clips-realtime clips-forwarder; do
  install -D -m 0644 "$s/deploy/journald/50-clips.conf" "%{buildroot}/usr/lib/systemd/journald@$unit.conf.d/50-clips.conf"
done

install -d %{buildroot}/usr/bin
ln -s /opt/clips/current/tools/bin/journal-cli %{buildroot}/usr/bin/journal-cli

install -d %{buildroot}/opt/clips/releases
install -d -m 0750 %{buildroot}/etc/clips %{buildroot}/var/lib/clips %{buildroot}/var/log/clips %{buildroot}/var/lib/clips/upgrade
install -d -m 0700 %{buildroot}/var/lib/clips/backup
install -d -m 0700 %{buildroot}/etc/clips/secrets

# --------------------------------------------------------------------------------------------------------------
%pre -n clips-deploy
# 로그인 셸 없는 서비스 계정(OP-N3). 이미 있으면 그대로 쓴다.
getent group clips >/dev/null || groupadd --system clips
getent passwd clips >/dev/null || useradd --system --gid clips --home-dir /var/lib/clips --no-create-home \
  --shell /sbin/nologin --comment "clips service" clips
exit 0

%post -n clips-deploy
systemctl daemon-reload >/dev/null 2>&1 || :

%preun -n clips-deploy
# 지울 때만(업그레이드가 아니라) 감사 정리 타이머를 멈춘다(작업 FX5). 남겨 두면 없는 명령을 시간마다 부른다.
if [ "$1" -eq 0 ]; then
  systemctl disable --now clips-audit-upkeep.timer >/dev/null 2>&1 || :
fi

%postun -n clips-deploy
systemctl daemon-reload >/dev/null 2>&1 || :

# --------------------------------------------------------------------------------------------------------------
%files -n clips-deploy
/usr/sbin/clips-install
/usr/sbin/clips-ctl
/usr/sbin/clips-upgrade
/usr/sbin/clips-backup
/usr/bin/journal-cli
/usr/lib/systemd/journald@clips-server.conf.d
/usr/lib/systemd/journald@clips-ingest.conf.d
/usr/lib/systemd/journald@clips-realtime.conf.d
/usr/lib/systemd/journald@clips-forwarder.conf.d
%{share_dir}
%{_unitdir}/clips.target
%{_unitdir}/clips-server.service
%{_unitdir}/clips-ingest.service
%{_unitdir}/clips-realtime.service
%{_unitdir}/clips-forwarder.service
%{_unitdir}/run-clips-journal.mount
%{_unitdir}/clips-audit-upkeep.service
%{_unitdir}/clips-audit-upkeep.timer
%dir /opt/clips
%dir /opt/clips/releases
%dir %attr(0750, root, clips) /etc/clips
%dir %attr(0700, root, root) /etc/clips/secrets
%dir %attr(0750, root, clips) /var/lib/clips
%dir %attr(0750, clips, clips) /var/log/clips
%dir %attr(0750, root, clips) /var/lib/clips/upgrade
%dir %attr(0700, clips, clips) /var/lib/clips/backup

%files -n clips-server
%dir %{rel_dir}
%{rel_dir}/runtime
%{rel_dir}/server
%{rel_dir}/console
%{rel_dir}/VERSION

%files -n clips-ingest
%dir %{rel_dir}
%{rel_dir}/ingest
%{rel_dir}/schema

%files -n clips-realtime
%dir %{rel_dir}
%{rel_dir}/realtime

%files -n clips-forwarder
%dir %{rel_dir}
%{rel_dir}/forwarder

%files -n clips-tools
%dir %{rel_dir}
%{rel_dir}/tools
