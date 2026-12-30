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
# Mold 변경 검증 절차
## SharedFS 기본 기능과 CSI 연동의 독립 검증
31번과 22번에서 아래 두 묶음을 각각 실행한다. 각 하위 변경은 양쪽의 영향 범위를 확인하고 마지막에는 동일한 최종 후보로 두 묶음 모두 다시 실행한다. Mold와 Headlamp UI만 사용하며 한쪽의 결과를 다른 쪽의 증거로 대체하지 않는다.

- [ ] **SharedFS 기본 기능**. 별도 번들 없이 신규 시스템 VM으로 NFS·SMB·iSCSI·NVMe-oF를 최초에 모두 활성화한다. 수동 클라이언트에서 네 서비스 동시 접속·마운트와 고유 파일 쓰기·재읽기를 확인한다. 서비스별 추가·수정·권한·차단·삭제, DATA 추가·확장과 지원 제약, 사전점검·작업 내역, 설정 백업·복구, 중지 후 시작·재시작 후 기존 데이터와 재접속, 선택 회수 및 전용 자원 정리까지 확인한다. 제약이 있으면 사전 차단과 사용자 안내를 검증한다.
- [ ] **CSI 기능**. 공식 기준과 후보 이미지 ID를 확인한다. 신규·기존 소스 4종 동시 요청, 복수 PVC, 실제 I/O, 활성 중 추가, 인증 실패, 다른 Worker로 재배치 및 ACL 회수, 장치 식별, 중지·시작, Delete·Retain, 수동 서비스 공존을 검증한다. 실패한 원래 PVC와 대체 요청을 별도 기록한다.
- [ ] 환경별로 두 묶음의 최초 결과·결함 이슈·수정 커밋·재시험 자료를 분리한다. 미실행 항목은 통과로 계산하지 않는다.

## 작업 재실행과 영향 확인
1. 변경 전 서비스별 수동 공유 이름, DATA 식별자, Target·ACL, 파일 표식을 기록한다. 변경 요청 직후 작업 내역의 식별자와 진행 단계를 저장한다.
2. 창을 닫고 다시 열어 같은 작업으로 이어지는지 확인한다. 재시도 시 기존 작업과 새 작업의 관계, 승인 조건, 실제 변경 수를 비교한다.
3. 회수 전후 세션 수와 DATA 목록을 대조한다. 사용 중인 다른 서비스의 파일을 다시 읽고 원본과 비교한다.
