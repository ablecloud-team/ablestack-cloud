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

# 보호 및 중단 회귀 확인

볼륨과 VM 화면은 작업 전 기능을 조회한다. resizeVolume과 오퍼링 변경 작업은 조회 결과를 신뢰하지 않고 다시 검사한다. 보호 경합을 확인할 때는 조회와 실행 사이에 아래 상태를 바꾸고 작업 이력, 사용량, 파일 길이와 오퍼링 ID를 비교한다.

| 조건 | 기대 동작 | 검증 범위 |
|---|---|---|
| FT 보호 또는 DR의 RESIZE 제한 | 보호 규칙에 따라 거부. 해제 뒤에는 다시 조회 | 서버 정책 및 호출 경로 확인. 실제 보호 등록·해제는 수행하지 않음 |
| 백업 정책·기존 백업 | 백업 가드가 금지한 조합은 거부. 실행 직전 재검사 | BackupVolumeGuardTest 및 BackupVolumeAllocationServiceTest |
| 공유 참조 | 단독 변경 불가 시 차단 | SharedVolumeBackupGuardTest, 서버 호출 경로 |
| Fast Clone Flatten | pending, running 중 크기 및 오퍼링 변경 거부 | VolumeAllocationMutationTest, CloneCopyFailureTest |
| 스냅샷 | 미백업 상태와 VM 스냅샷 제한 유지 | 서버 가드, 격리 RBD 스냅샷 복사 및 확장 |
| 암호화 | 오퍼링 전환으로 암호화 속성을 변경할 수 없음 | 호환성 판정. 실제 키 관리 서버 연동 제외 |
| VM 이동·분리 | 계획의 VM, 풀, 경로를 다시 비교. 대상이 바뀌면 중단 | 엔진 및 서버 단위 시험 |
| Legacy Thin | 기존 검증 및 실행 경로 유지 | VolumeAllocationMutationTest |
| 동시 요청과 재시작 | 같은 볼륨의 활성 작업 하나만 허용. 응답이 사라지면 자동 재쓰기 금지 | VolumeResizeJournalTest, H2 독립 연결과 재개 |
| 공간 부족·부분 할당 | 용량 사전 검사. 불확실한 결과는 원본과 신규 쓰기를 보존 | Agent 격리 시험 및 RBD 중단 시험 |
| QoS 또는 DB 반영 실패 | 크기 반영 후 오퍼링 변경만 재시도. 사용량 중복 금지 | H2 트랜잭션, libvirt 제한 적용 시험 |

실제 FT·DR 장애 전환, 운영 백업 복구, 운영 Agent 통신 차단은 시험 범위에서 제외했다. UI는 지원 여부와 공통 거부 사유를 확인하고, 개별 보호 사유와 차단 전후의 저장소 상태는 서버·엔진 시험과 구분해 해석한다.
