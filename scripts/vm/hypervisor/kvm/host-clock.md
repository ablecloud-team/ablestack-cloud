# Mold KVM 호스트 시각 관리

골든 이미지에서 호스트 시각 추종은 필수다. Linux에서는 Tools의 ptp_kvm과 chrony를 사용한다. VM이 실행되는 호스트의 가상 PHC를 직접 읽으므로 게스트에 외부 시간 서버를 지정하지 않는다. 호스트 쪽 Linux 시각 쓰기는 금지한다.

Windows에서는 관리자가 지정한 템플릿과 VM에 한해 QGA의 UTC 시각을 측정한다. 호스트 chrony 정상, QGA 지원, 안정된 로컬 실행 상태, Windows 게스트, RTT 10ms 이하가 필요하다. 100ms 초과 3초 이하만 양방향으로 보정한다. 시각 역행이 허용되지 않거나 AD 및 외부 W32Time 원본이 활성인 VM에는 windows-step을 적용하지 않는다. 이 조건은 등록 전에 관리자가 확인해야 한다. 관찰 전용은 골든 이미지 합격 조건을 충족하지 않는다.

## 설치

모든 대상 호스트에서 python3-libvirt와 chrony를 확인한다. 이 디렉터리를 /usr/share/cloudstack-common/scripts/vm/hypervisor/kvm에 배치한 후 다음 명령을 실행한다.

~~~sh
install -d -m700 /etc/cloudstack/agent/host-clock.d
install -m644 mold-host-clock.service mold-host-clock.timer /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now mold-host-clock.timer
~~~

정책이 없는 기존 VM과 시스템 VM에는 쓰지 않는다. 호스트별 정책 파일은 /etc/cloudstack/agent/host-clock.d/VM_UUID.policy 이며 windows-step, observe, off 중 한 값이다. 모든 이동 대상에 동일한 정책을 배포한다. UUID가 없는 호스트에서는 시간 쓰기를 실행하지 않는다. 해제할 때 모든 호스트에서 off를 먼저 적용하고 중지 상태를 확인한 뒤 파일을 제거한다. VM 삭제 시 해당 파일과 /run/mold-host-clock/VM_UUID.json도 제거한다.

## 관리와 진단

신뢰할 수 있는 관리 노드에서 Mold API용 CloudMonkey 프로필과 호스트별 SSH 별칭을 준비한다. 호스트 공개 키 검증을 활성화하고 계정과 인증 자료는 정책 파일에 넣지 않는다. 다음 구조에서 호스트 UUID는 Mold가 반환한 hostid이고 값은 운영자가 미리 지정한 SSH 별칭이다.

~~~json
{
  "zone": "ZONE_UUID",
  "hosts": {"HOST_UUID": "node-alias"},
  "templates": {"WINDOWS_GOLD_TEMPLATE_UUID": "windows-step"},
  "instances": {"EXCEPTION_VM_UUID": "observe"}
}
~~~

관리자가 승인한 설정으로 python3 mold_clock_reconcile.py policy.json 을 실행한다. instances 정책이 templates 기본 정책보다 우선한다. 실행 중인 VM만 처리한다. 등록된 VM의 주기 보정은 별도의 호스트 타이머가 담당한다. 정책 파일에서 항목을 빼는 것만으로 배포된 정책을 해제할 수 없다. 중지 VM의 정책 변경은 호스트에서 직접 한다.

신규 등록과 상태 갱신을 자동화하려면 관리 노드에서 위 명령을 일정 간격으로 실행한다. 초기 등록 후 다음 호출부터 Mold의 VM 설정 hostclock.status에 측정 시각, 편차, 왕복 지연과 상태를 게시한다. 사용자 수정이 가능한 표시용 값이다. 권한 판단과 시각 보정에 사용하지 않는다. 표시된 UTC 시각이 오래됐으면 호스트의 JSON 및 journalctl -u mold-host-clock.service 에서 실제 상태를 확인한다. 시간 원본, 마지막 정상 시각, 비활성 및 실패 상태를 구분한다. 과도한 편차와 부분 실패는 자동 재설정 전에 원인을 조사한다.
