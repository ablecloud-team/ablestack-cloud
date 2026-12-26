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

# Europa 가상 라우터 기본 대역폭 전환

신규 설치에서 `network.throttling.rate` 기본값은 10000Mbps다. Guest와 Public NIC는 게스트 네트워크 오퍼링의 명시값을 우선 사용한다. 명시값이 없으면 Zone 설정, 전역 설정 순서로 적용한다. 0은 무제한이다. 사용자 VM 기본 NIC의 `vm.network.throttling.rate`는 별도로 유지한다.

## 업그레이드

1. 변경 전에 `listConfigurations`로 전역 및 Zone별 값을 기록한다. `listNetworkOfferings`의 유효값만으로 명시 여부를 구분할 수 없어 필요하면 아래 읽기 전용 조회와 운영 정책을 대조한다. 공유 오퍼링과 기본값을 상속하는 다른 네트워크도 영향 범위에 포함한다.

   ```sql
   SELECT name, value, default_value FROM configuration WHERE name = 'network.throttling.rate';
   SELECT id, name, value FROM data_center_details WHERE name = 'network.throttling.rate';
   SELECT id, uuid, name, nw_rate FROM network_offerings WHERE removed IS NULL;
   ```

2. 기존 설치에서 ConfigDepot은 저장된 value를 보존한다. 종전 기본값 200을 상속하던 환경임을 확인한 후 관리 API `updateConfiguration`에 name=network.throttling.rate, value=10000을 전달한다. 전역에 별도 정책이 있으면 대상 zoneid를 지정한다. 200으로 명시한 정책, 무제한, 다른 사용자 지정 값은 보존한다. 오퍼링 자체에 제한이 있으면 대상 네트워크만 동일 서비스 구성의 10Gbps 전용 오퍼링으로 전환한다. 서비스 재구성이 필요할 수 있으므로 활성 작업과 점검 시간을 확인한다.
3. `listNetworkOfferings`의 유효값과 신규 검증 VR의 Guest·Public NIC를 확인한다. 관리 서버 바이너리 변경 후 재기동 전에는 API의 defaultvalue가 이전 값을 표시할 수 있다. 실제 속도는 동적 설정 value와 오퍼링으로 확인한다.

## 실행 중인 KVM VR

- 대상 VR의 ID, 호스트, Guest·Public MAC, 기존 양방향 속도, NAT, 연결 상태를 기록한다. 관리 NIC는 제외한다. 중복 VR은 활성·대기 양쪽을 확인한다.
- 영구 설정 반영 후 지원되는 호스트에서 해당 MAC별로 다음을 실행한다. 실행 중인 임시 도메인에 --config를 적용하지 않는다.

  ```bash
  virsh domiftune "$router" "$mac" --live
  virsh domiftune "$router" "$mac" --live --inbound 1250000,1250000 --outbound 1250000,1250000
  virsh dumpxml "$router"
  tc class show dev "$tap"
  tc filter show dev "$tap" ingress
  ```

- XML의 average와 peak 1250000, HTB와 police 10Gbit, NAT와 게스트 연결을 확인한다. 검증 전용 네트워크에서 VR 재생성 후 같은 값을 다시 확인한다. 동작 중인 공유 VR을 시험 목적으로 재생성하지 않는다.
- 같은 경로에서 변경 전후 단일·4스트림 양방향 처리량, 재전송, CPU와 백업 읽기 바이트를 비교한다. NFS 대기 요청은 XID와 완료 건수로 별도 판정한다.
- 실패 시 변경한 전역 또는 Zone 설정과 오퍼링 연결을 이전 상태로 복구하고 양쪽 MAC의 실시간 설정을 원래 값으로 되돌린다. 종전 200Mbps에 양쪽 peak가 동일했다면 25000,25000을 사용한다. 백업이 진행 중인 공유 경로는 강제로 재시작하거나 마운트를 해제하지 않는다.
