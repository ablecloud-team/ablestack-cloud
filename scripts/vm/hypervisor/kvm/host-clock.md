<!--
 Licensed to the Apache Software Foundation (ASF) under one
 or more contributor license agreements.  See the NOTICE file
 distributed with this work for additional information
 regarding copyright ownership.  The ASF licenses this file
 to you under the Apache License, Version 2.0 (the
 "License"); you may not use this file except in compliance
 with the License.  You may obtain a copy of the License at

   http://www.apache.org/licenses/LICENSE-2.0

 Unless required by applicable law or agreed to in writing,
 software distributed under the License is distributed on an
 "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 KIND, either express or implied.  See the License for the
 specific language governing permissions and limitations
 under the License.
 -->

# Mold KVM 실행 호스트 시각 동기화

새 Windows VM은 운영체제 유형을 Windows로 지정해 생성하면 자동으로 관리된다. VM별 등록이나 사용자 데이터가 필요 없다. 배포 전의 VM, 시스템 VM, KVM 이외의 VM과 삭제된 VM은 제외된다. 관리자가 설정한 도입 기준 이후의 VM만 관리한다. Linux는 Tools 통합 ISO가 ptp_kvm과 chrony를 구성하며 이 서비스에서 시간을 쓰지 않는다.

## 플랫폼 설치

1. KVM 호스트마다 Python 3, libvirt Python 바인딩, chrony 및 로컬 chronyc 조회를 확인한다. mold_host_clock.py를 /usr/share/cloudstack-common/scripts/vm/hypervisor/kvm에 넣고 mold-host-clock.service와 mold-host-clock.timer를 /etc/systemd/system에 설치한다. systemctl daemon-reload, systemctl enable --now mold-host-clock.timer를 실행한다.
2. 단일 활성 관리 서버에서 cloud 데이터베이스에 mold-clock.sql을 한 번 적용한다. 설치 당시 다음 VM 번호를 기준으로 등록 범위가 시작된다. 기존 VM을 보호하기 위해 이 값을 낮추지 않는다. 로컬 전용 mold_clock 계정에는 cloud.mold_clock_inventory의 SELECT 및 cloud.mold_clock_publish 프로시저의 EXECUTE만 허용한다. 전체 VM 테이블 쓰기 권한을 부여하지 않는다.
3. 관리 서버의 /var/lib/mold-clock/config.json은 root 전용(0600) 파일로 만든다. password는 위 전용 계정의 임의 암호이며 hosts는 신뢰하는 Mold 호스트 UUID와 SSH 별칭 또는 주소의 대응표다. 새 호스트를 편입할 때도 이 목록과 호스트 키를 등록한다. 사용자 입력이나 게스트에서 제공한 주소를 사용하지 않는다. 관리 서버가 등록된 호스트에서 정해진 교환 명령만 실행할 수 있도록 SSH 접근을 제한한다.

~~~json
{
  "password": "<local-service-secret>",
  "hosts": {"<host-uuid>": "<verified-host>"},
  "templates": {},
  "instances": {}
}
~~~

4. PyMySQL을 설치하고 mold_clock_dispatch.py를 /usr/local/libexec에 배치한다. mold-clock-dispatch.service와 mold-clock-dispatch.timer를 /etc/systemd/system에 설치한다. systemctl daemon-reload, systemctl enable --now mold-clock-dispatch.timer를 실행한다. 다중 관리 서버에서는 동시에 둘 이상 실행하지 않는다.
5. Vue UI에서 VM 상세의 호스트 시간 동기화와 상태 변경 이력을 확인한다. 기존 listVirtualMachines(details=all)의 hostclock.status는 표시 전용이다. 사용자가 편집 가능한 상세 정보는 권한이나 보정 입력으로 사용하지 않는다.

## 운영 기준

관리 서버는 약 6초 간격으로 실제 실행 호스트에만 24초 유효한 승인을 보낸다. 승인 만료·VM 이동·정지·일시정지·libvirt 작업 중·비정상 호스트에서는 쓰지 않는다. 권한은 /run/mold-host-clock/leases 아래 런타임 파일에만 둔다. 운영자가 VM별 파일을 직접 만들 필요가 없다. 관리 서버가 중단되면 승인이 만료되어 쓰기가 중단된다. 관리 서버의 templates와 instances는 예외 진단에만 사용하며 VM, 템플릿, 기본값 순으로 적용한다. off와 observe는 시험 또는 비상용이며 필수 동기화를 충족하지 않는다. Windows 기본값은 windows-step이다.

15초 주기로 호스트 UTC와 QGA UTC의 편차를 검사한다. 호스트 chrony, 게스트 종류와 QGA 기능, Windows 시각 원본, 로컬 실행 상태를 확인한 뒤 RTT 10ms 이하와 편차 절댓값 100ms 초과 3초 이하에서 양방향으로 보정하고 재측정한다. 큰 오차와 외부 원본, 확인할 수 없는 원본, 시간 역행에 민감한 업무에서는 관리자가 원인을 먼저 확인한다. 현재 Windows 원본 인식은 영문 Local CMOS Clock과 Free-running System Clock을 지원한다. 고정 w32tm 조회는 읽기 전용이며 설정에는 QGA guest-set-time만 사용한다.
일시정지가 관찰되었거나 복원으로 도메인 번호가 바뀐 경우에만 3초를 넘는 지연을 예외 처리한다. 마지막 정상 확인 이후 300초 이내이며 지연이 경과 시간에 500ms를 더한 값 이하일 때만 앞으로 보정한다. 큰 역방향 보정은 계속 차단한다.

측정 원본은 /run/mold-host-clock/VM_UUID.json, 이력은 journalctl -u mold-host-clock.service와 관리 서버 journalctl -u mold-clock-dispatch.service에서 확인한다. 상태 API는 최근 12회 변경을 보관한다. 75초 이상 지난 표본은 UI가 지연으로 표시한다. 상태 기록과 보정은 비동기다. 장애 시 관리 서버 타이머를 먼저 중지하고 승인 만료 후 호스트 타이머를 중지한다.
