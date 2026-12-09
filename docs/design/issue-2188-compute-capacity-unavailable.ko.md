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

# Mold 컴퓨트 사용량 수집 실패 표시

[이슈 #2188](https://github.com/ablecloud-team/ablestack-cloud/issues/2188)에서 컴퓨트 패널의 사용된 CPU·메모리 표시를 정의한다.

## 화면 구조

정상과 수집 실패에 같은 행을 사용한다. 제목, 막대와 우측 비율 영역, 가운데 정렬된 하단 설명의 순서를 유지한다. 값을 사용할 수 없으면 같은 크기의 빈 트랙을 표시하고 우측 비율 영역에서 수치만 숨긴다. 하단 설명에는 실측 사용량과 물리 총량 대신 수집 실패 사유를 표시한다. 라이트·다크 테마에서 기존 트랙과 글자색을 사용하고, 좁은 화면에서는 설명 줄바꿈을 허용한다. 접근성 이름과 설명으로 항목명과 사유를 전달한다.

## 데이터와 문구

| 상태 | 하단 설명 |
| --- | --- |
| 유효한 실측값 | 기존 사용량과 물리 총량 |
| 단절이 확인된 에이전트로 인해 실측 불가 | 에이전트 연결 실패 |
| 일부 호스트만 측정됨 | 일부 호스트 측정 불가 |
| 측정값이 없거나 원인을 확정할 수 없음 | 측정값 없음 |
| 클러스터 정보 요청 실패 | 컴퓨트 사용량 조회 실패 |

- [CapacityDashboard.vue](../../ui/src/views/dashboard/CapacityDashboard.vue)의 `summarizePhysicalCompute()`는 집계 가능 여부와 사유를 별도로 반환한다. `computeCapacityBars`가 사용된 CPU·메모리 행을 할당량 조회 결과와 독립적으로 구성한다. 실제 사용량이 0이면 기존 0% 수치와 총량을 표시한다.
- [클러스터 관측 응답](../../server/src/main/java/com/cloud/capacity/CapacityAdmissionObservation.java)의 `MISSING`만으로 단절 여부를 판단할 수 없다. 명시적 단절이 선택한 범위의 미수집 원인으로 확인되는 경우에만 선택적 사유 코드를 사용한다. 사유 없는 이전 응답과 알 수 없는 코드에는 기본 문구를 적용한다. 번역 키는 한·영을 함께 정의한다.
- Zone 전환과 재조회에서 같은 요청의 실측값과 사유를 사용한다. 부분 집계는 전체 실측치로 표시하지 않는다. 할당된 CPU·메모리와 GPU는 기존 계산과 표시 조건을 적용한다.

## 인수 조건

- [ ] 정상 → 미수집 → 복구 전환에서 두 막대의 위치와 간격이 유지되고, 복구 후 수치가 다시 표시된다.
- [ ] 실제 0%, 부분 수집, 확인된 에이전트 단절, 원인 미확인, 조회 실패를 각각 검증한다.
- [ ] 단일 Zone과 전체 Zones, 라이트·다크, 데스크톱과 390px 화면에서 트랙 대비와 사유 줄바꿈을 확인한다.
- [ ] `ComputeCapacityBars.spec.js`에서 상태 전환을 검증한다. 서버 사유 코드가 추가되면 명시적 단절과 일반 미수집에 대한 클러스터 관측 테스트를 추가한다.
