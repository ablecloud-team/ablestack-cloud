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

# 자동 펜싱과 수동 펜스 확인의 결과 일치

[이슈 #2268](https://github.com/ablecloud-team/ablestack-cloud/issues/2268)의 Mold 관리형 X-COLO FT와 manual-block 경합을 개선한다.

## 현재 코드와 재현 결과

- FtctlServiceImpl.confirmFtctlFence는 원본 정지를 확인한 뒤 FENCE_CONFIRM, FAILOVER_PREPARE, 보조 기동 및 FAILOVER를 실행한다. 잠금 충돌 후 완료 판정은 failed_over 전송 상태와 manual-fenced 상태를 요구한다.
- reconcileFtSourceIncident는 원본 VM·호스트·보호 세대에 일치하는 vm_stopped_fenced 증거를 검증한다. promoteFtSecondary는 보호 레코드 ID와 세대로 만든 operation_id를 피어에 전달하고, 성공 확인 후 failed_over, colo_failover, secondary, vm-fenced와 승격 세대를 기록한다.
- 이슈의 재현에서는 수동 요청의 후속 FAILOVER가 xcolo_another_fence_owns_source로 실패한 뒤 동일 피어가 자동으로 승격됐다. 별도 소유권 경합이 실제 발생했으므로 오류 문자열만으로 성공을 판정하면 잘못된 상태를 반환할 수 있다.

## 관리 서버 변경 설계

1. 수동 확인과 자동 조치가 동일한 활성 보호 레코드, 세대, 원본 VM·호스트 및 보조 VM·대상 호스트를 기준으로 판정하는 경로를 공유한다. 자동 승격에 이미 사용하는 operation_id를 작업 식별자로 재사용한다.
2. 펜스 확인과 보조 기동·NIC 인계·승격의 각 부수 효과 전에 최신 보호 상태와 소유권을 대조한다. 동일 작업의 진입을 관리 서버 간에도 직렬화하고, 역할 변경 요청 전 작업 식별자와 소유 경로를 지속 상태로 기록한다. 메모리의 cloudManagedFailoverLocks는 한 관리 서버 내 동시 실행을 제한하는 용도로 사용한다.
3. 응답 지연이나 관리 서버 재시작 후에는 현재 보호 세대와 피어의 확인 결과를 다시 대조한다. 기존 요청과 같은 작업이 피어에서 완료된 경우 해당 결과를 반영한다. 응답 유실만으로 새 식별자의 승격을 시작하거나 펜스 소유권을 인계하지 않는다.
4. FtctlActionResponse에는 수동 확인이 반환한 결과 유형과 필요한 작업 식별자·사유를 제공한다. 스케줄러가 진행하는 자동 작업은 보호 상태 조회와 같은 식별자로 연결한다. 수동 API 비동기 작업의 응답 완료와 피어 승격 완료를 작업 이력에서 구분한다.

| 확인된 상태 | 수동 요청 결과 |
| --- | --- |
| 같은 VM·세대·피어의 자동 작업이 진행 중 | 같은 작업의 진행 상태를 반환한다. |
| 같은 작업의 피어 승격과 원본 펜스가 확인됨 | 자동 승격 완료와 실제 펜스 상태를 반환한다. |
| 수동 펜스에 대한 소유권이 확인됨 | 기존 수동 확인과 승격 흐름을 진행한다. |
| 세대 또는 대상 불일치, 소유권이 불명확하거나 피어 승격이 미확인 상태 | 차단 사유를 반환하고 역할 전환을 보류한다. |

원본 재기동 차단, 단일 쓰기 주체, 펜스 해제 조건을 유지한다. HA·DR과 원격 Mold 호출은 기존 수동 요청 및 자격 증명 계약을 유지한다.

## 장애보호 탭과 작업 이력

- FtctlTab.vue의 runAction, startActionJobPolling, 보호 상태 갱신이 같은 결과 유형을 사용한다. 자동 펜싱 진행, 자동 승격 완료, 확인이 필요한 충돌을 구분해 표시한다. 다른 VM이나 세대에서 돌아온 이전 응답은 현재 버튼에 반영하지 않는다.
- 진행 중에는 펜스 확인 중복 제출을 막고 상태를 갱신한다. 수동 펜스는 기존 해제 조건을 따르고, 확인된 자동 펜스는 현재 페일백 자격에 따라 버튼을 갱신한다. 보류된 상태는 표준 비활성 툴팁으로 사유를 안내한다.

## 검증 계획

- FtctlServiceImplTest에서 자동 승격 진행 중·완료 직후, 증거 불일치, 같은 요청의 중복 제출 및 승격 응답 유실 후 관리 서버 재시작을 검증한다. 보조 기동·NIC 인계·승격 호출 횟수와 원본 재기동 방지 상태를 확인한다.
- FtctlTab.spec.js에서 진행과 완료가 동일한 이력으로 연결되는지, 실패 사유와 버튼 상태가 최신 보호 상태를 따르는지 검증한다. 라이트·다크 모드에서 메시지와 툴팁을 확인한다.
- 전용 FT 검증 VM으로 자동·수동 경합을 각각 재현한다. 피어 승격이 한 번만 실행되고 활성 측, 펜스 상태와 작업 이력이 일치하는지 확인한다. 수동 펜스 해제 및 자동 펜스 경로 각각에서 역방향 복사, 원본 복귀, 보호 재활성화, 데이터 SHA-256 및 일반 보호 해제를 확인한다.
