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

# 31 Mold 최초 통합 인수 기록

아래 표는 온라인 확장 범위를 확대하기 전의 기록이다. ROOT 및 Local 정지 요구를 포함한 이전 결과는 [온라인 확장 재검증](online.ko.md)과 [현재 운영 가이드](operations.ko.md)를 우선해 해석한다.

기준 커밋 82b2a3219f9. 31·32 KVM 호스트 각 3대의 Agent 표시는 4.23.0.0-Mold.Europa-202612221216이다. 시험용으로 변경 클래스만 덮어쓴 Agent와 관리 서버를 사용했다. 배포본 전체를 교체하지 않았다. 31 RBD와 32 RBD, 31 GFS2 및 HOST 범위 Local 6개가 Up이었다. 실제 Local 파일 시험은 31-1에서 진행했다.

전용 VM vr2396-7ed7-31과 vr2396-7ed7-32에서 실행했다. ID는 Mold 비동기 작업 UUID 앞 8자리다. GiB 기준이며 모의·격리 시험에는 Mold 작업 ID가 없다. API로 시작한 건과 화면에서 시작한 건은 구분한다.

| 번호 | 대상과 기대 | 결과와 증거 |
|---|---|---|
| 01 | 정지 ROOT 확장 | 성공. 31 RBD 10→11, 5230067f |
| 02 | 실행 ROOT 정지 안내 | 차단. b9145c46 OFFLINE_RESIZE_REQUIRED |
| 03 | 정지 DATA 확장 | 성공. 31 Local 2→3 ea1fe3ed |
| 04 | 실행 DATA 정책별 판정 | 31 RBD 2→3 69f70298, 32 RBD 2→3 68724613, GFS2 2→3 527fe566 성공. Local 70e4df6f 정지 안내 |
| 05 | 미연결 DATA 확장 | 32 RBD e69c4d3d, GFS2 01140a90 1→2 성공. Local 1c475762 측정값 누락 차단 뒤 61083245 성공 |
| 06 | 연속 3회 | Local 1→2→3→4, 61083245·ea1fe3ed·b68d1360. 32 RBD도 1→2→3→4 |
| 07 | 동일 용량 변경 | 성공. 31 RBD 2bc10332에서 4 유지 |
| 08 | 증가 용량 변경 | 성공. 31 RBD b69f4ad1에서 3→4 |
| 09 | 사용자 정의→고정 | 08에서 fixed 오퍼링 확인 |
| 10 | 고정→사용자 정의 | 07에서 custom 오퍼링 확인 |
| 11 | 정책 불일치 거부 | 943b1427 ALLOCATION_CONVERSION_UNSUPPORTED |
| 12 | 축소 거부 | 4aa87d57 ALLOCATION_SHRINK_UNSUPPORTED |
| 13 | 공간 부족 시 쓰기 금지 | 격리 Agent의 부족 시험. 실제 풀 고갈은 미실시. 1c475762는 첫 측정값 누락으로 별도 기록 |
| 14 | 보호 중 변경 차단 | [보호 회귀](protection.ko.md)와 UI 모의 시험. 실제 FT·DR 보호 등록·해제 미실시 |
| 15 | Agent 응답 유실 후 재쓰기 금지 | 격리 저널 및 복구 모의 시험. 공용 호스트의 실행 중 연결 강제 차단 미실시 |
| 16 | 관리 서버 재기동 후 중복 반영 금지 | 장애 복구. 79e7cd5c는 물리 확장 후 실패. 수정·재기동 뒤 ded69192에서 동일 저널 완료. 계정 사용량 20,471,961,616,384 B 유지 |
| 17 | 중복 요청 단일 반영 | 32 RBD 0858e2dc 완료, 0202c3f0 ALLOCATION_STALE_VOLUME 차단. 목표가 다른 요청은 H2 시험 |
| 18 | Legacy Thin 유지 | 31 RBD d9163924에서 2→3 성공. 31 태그를 32 VM에 붙인 413acf14는 배치 거부, 31에서 c72c741c로 재검증 |
| 19 | 지원 복원과 미지원 제한 | Legacy 00985804 백업 및 57e3ecb2 복원 3 GiB 일치. 명시적 0e9b8099 백업 후 복원은 ALLOCATION_OPERATION_UNSUPPORTED 차단 |
| 20 | 재기동 후 게스트 재인식 | 32 a7c478df 재부팅 후 4 GiB. 31 3042bad9 시작 후 ROOT 11, Local 5, RBD 4, GFS2 3, Legacy 3 확인 |

## 실제 화면과 작업 연결

31 Mold에 정적 파일만 배포했다. WEB-INF와 HTTP 200을 배포 전후 확인했다. 시작 페이지 SHA-256은 666f9ec85c991b75e4805253ae726843c89f650b0fc23debf5e65ce6db5a8caf, 기능 조회 번들은 6047b8a82c4a74acf68c382a44020dc0084e1376009b2abbd88f9f825d3a45b2다. 기능 변경 이후 9c80f4ffe43에서 Vue 주석의 라이선스 공백만 수정하고 UI 단위 시험 66건을 다시 실행했다.

- 한국어 볼륨 상세에서 정지 VM의 Local을 4→5 GiB로 확장했다. 1631b139 완료 메시지, API 및 DB 크기, libvirt 5,368,709,120 B와 게스트 일련번호를 확인했다. 계정 기본 저장소 사용량은 20,490,215,227,392→20,491,288,969,216 B였다. VM 실행 후 다시 열어 정지 안내와 크기 입력 비활성화를 확인했다.
- 같은 화면에서 RBD의 호환 고정 오퍼링을 검색해 변경했다. 2589f4fd 성공 후 4 GiB와 RAW/off 유지 및 DB의 fixed를 확인했다. QoS 수치 변경은 별도 격리 VM에서 읽기·쓰기 10·20 MiB/s 및 100·200 IOPS로 검증했다. 게스트와 도메인의 장치 순서가 달라 일련번호와 경로로 대조했다.

## 무결성 및 정리

게스트 에이전트의 원시 장치 쓰기 권한이 제한되어 보안 설정을 유지하고 미연결 이미지에 기록했다. 각 1 MiB 블록의 SHA-256을 비교했다. 1023 MiB 위치는 1→2 GiB 전후, 1536 MiB는 확장 후 쓰기와 재읽기 결과다. Local과 GFS2는 다음 확장 후에도 두 위치를 확인했다.

| 저장소 | 1023 MiB | 1536 MiB |
|---|---|---|
| 31 Local | ba81044003015e092c41ea81d1eb5ce49d009e8740179723557393393d237807 | 3413ed0bc486acbb60f5493707758111dcbd7a14fa08dc80155c79083b34d81b |
| 31 GFS2 | 474c85e84514a5957f30c67dfca696fc4a0760d4b4e800a1b86c88734380d626 | 9b854f2d14bde1d8cc0434240cc28547cdf52a492ec7dbab24d9b3c953492b43 |
| 32 RBD | bdd23776cd332e68b4966e574a9441c4a8c30aaff5cc96791ac79d725a03a952 | d5e7ac833e9e0a1ee3554ffebaaff285fad10333239e4a25a6d47bad2ecaae42 |

31 Legacy RBD 원본과 복원본의 전체 SHA-256은 305b66a59d15b252092fbda9d09711230c429f351897cbd430e7b55a35fd3b97로 일치했다. 전용 VM 784·785를 정리하고 볼륨 1201~1208 모두 Expunged, 스냅샷 2개 Destroyed, 오퍼링 5개 Inactive를 확인했다. 해당 RBD 이름, GFS2와 Local 파일, 실행 도메인이 남지 않았다. 확장 저널 13건 모두 COMPLETED, 활성 잠금과 시험 대상 미완료 용량 예약 0건이다. 기존 VM 상태별 수량은 Running 67, Stopped 28, Expunging 1, Error 1로 전후 동일했다. Zone 로컬 스토리지는 활성 상태로 유지했다.
