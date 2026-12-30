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

# 명시적 할당 볼륨의 확장과 오퍼링 변경

두 API는 현재 볼륨의 할당 계약과 실제 형식, 대상 오퍼링 및 목표 바이트를 기준으로 같은 계획을 사용한다. 사용자 정의 용량 여부는 할당 정책을 결정하지 않는다.

| 백엔드 | 형식 | 확장 검증 대상 정책 |
| --- | --- | --- |
| RBD | RAW | off, full |
| GFS2 | RAW | off, falloc, full |
| GFS2 | QCOW2 | metadata, falloc, full |
| Local | RAW | off |
| Local | QCOW2 | metadata |

위 표는 구현 대상이다. 실제 실행에는 현재 호스트가 보고한 백엔드·형식·정책·실행 모드별 확장 기능이 필요하다. 생성 기능으로 확장 가능 여부를 추론하지 않는다.

## 판정 순서

1. 기존 Legacy 요청은 기존 경로를 유지한다. 명시적 볼륨은 원본과 대상의 형식·정책이 일치해야 한다.
2. 원본의 생성·복사·가져오기 증거와 현재 형식을 확인한다. 증거가 누락된 경우 물리 변경을 중단한다.
3. 동일 용량은 메타데이터 변경만 허용한다. 축소는 거부한다. 증가 시 목표 용량과 현재 용량의 차이만 추가 할당한다.
4. 실행 중인 VM의 호스트 확인에 실패하면 오프라인 경로로 전환하지 않는다. 신규 영역을 게스트에 노출한 뒤 초기화하지 않는다.
5. 시간 초과 시 이미지 식별자와 실제 크기를 재확인한다. 자동 축소를 금지하고 완료 여부가 불명확한 할당은 복구 대상으로 보존한다.

## 확장 중단 시 판정 기준

관리 서버는 작업별로 volume_resize_operation에 시작 크기와 목표 크기, 풀과 이미지, 요청과 시도 번호, 실측값 및 증거를 보존한다. active_volume_id의 고유 제약은 동일 볼륨에 두 작업이 진행되는 것을 막는다. 완료 또는 전송 전 취소 시에만 점유를 해제한다. 작업 상태의 갱신에는 이전 단계, 시도 번호와 revision이 모두 일치해야 한다.

| 저장 상태 | 확인 사항 | 다음 조치 |
| --- | --- | --- |
| RESERVED | 아직 명령이 전송되지 않았고 원본 크기와 동일 | 권한과 보호 상태, 용량을 다시 확인한다. 전송 전 취소할 수 있다. |
| DISPATCHED, RECOVERY, VERIFYING | 작업자가 중단되었고 동일 이미지가 목표 크기에 도달 | 읽기 전용으로 결과를 검증한다. 신규 영역을 다시 초기화하지 않는다. |
| VERIFIED | 실제 크기와 할당 증거 검증 완료 | 크기와 자원 사용량을 작업 단계와 같은 트랜잭션에서 처리한다. |
| ACCOUNTED | 크기와 사용량 반영 완료 | 남은 QoS와 오퍼링만 처리한다. |
| COMPLETED, CANCELLED | 종료된 작업 | 기존 결과를 반환한다. |

작업자 생존 여부, 이미지 식별자, 할당 결과가 불명확하거나 전송 후 원본 또는 중간 크기가 관측되면 작업을 유지하고 수동 확인한다. 실제 볼륨을 축소하거나 DB의 활성 작업 행을 삭제하지 않는다. 운영자는 작업 ID와 시도 번호로 관리 서버·Agent 기록을 대조하고 실제 스토리지와 도메인의 크기를 확인한다. DB 연결을 유지한 채 원격 작업을 기다리지 않는다.
