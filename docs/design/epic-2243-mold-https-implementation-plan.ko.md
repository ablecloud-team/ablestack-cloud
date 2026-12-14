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

# Mold HTTPS 지원 통합 계획

[상위 Epic #2243](https://github.com/ablecloud-team/ablestack-cloud/issues/2243)

## 현재 동작과 영향

Europa는 [HTTPS 기본 배포 #2120](https://github.com/ablecloud-team/ablestack-cloud/pull/2120)에서 관리 API 기본 포트와 Mold 루트 CA를 도입했다. `scripts/installer/ensure-https-keystore.sh`는 실행 노드의 신뢰 저장소를 관리한다. `UnmanagedVMsManagerImpl`의 공통 URL 해석 결과는 V2K와 N2K 에이전트 명령에 이미 전달된다. 관리 서버의 CA가 KVM 워커의 도구 실행 환경에 없으면 URL이 올바르더라도 HTTPS 연결은 실패한다.

22.x 실환경에서 세 V2K 실행이 대상 Mold의 `getMigrationDiskControllerCapabilities`를 호출하다 TLS 검증에서 종료됐다. 동일한 Mold CA를 호출에 명시하면 TLS가 통과했고, 같은 q35/EFI/RBD 조건의 API는 `supported=true`를 반환했다. 호스트 실행 기록의 `failed`와 조회 응답의 `started/init`가 불일치해 UI는 `진행 중 / Init / 0%`를 유지했다.

## API 주소와 신뢰 정책

- 운영자가 명시한 광고용 API URL을 우선 사용하고, 기본 설정에서만 관리 노드 주소와 실제 활성 리스너로 URL을 조합한다. URL 파서로 스킴, 포트, IPv6 괄호, 프록시 경로와 `/client/api` 끝점을 처리한다. 이미 완전한 경로를 가진 설정의 접두사를 보존한다. HA/VIP는 관리 노드 개별 주소로 덮어쓰지 않는다.
- 상대 경로, 잘못된 스킴, 사용자 정보·쿼리·프래그먼트가 섞인 주소 및 외부 워커에서 도달 불가능한 루프백을 조기에 검증한다. 리다이렉트로 호스트, 포트 또는 스킴이 변경되면 서명 정보 전송을 중단한다. HTTPS 검증 실패는 작업 오류로 반환한다. 기존 HTTP는 명시적으로 구성된 엔드포인트에서 유지한다.
- 공인 CA는 시스템 신뢰를 사용한다. Mold 사설 CA와 기관 CA는 검증된 관리 채널 또는 운영자가 배치한 번들로 공급하고 대상 주소에 연결한다. TLS 리프를 최초 연결에서 자동 신뢰하는 방식은 배제한다. Mold HTTPS CA, CloudStack 에이전트 CA, vCenter/ESXi 및 Prism 소스 CA는 역할이 서로 다르므로 각 연결에 해당 프로필만 사용한다.
- CA 번들에는 공개 인증서 체인만 보관한다. 서명 키나 API 자격 증명을 번들에 포함하지 않는다. 식별자, 지문 및 상태를 지원하고 재동기화는 멱등이어야 한다. 호스트 설치·업그레이드·등록·재연결, 여러 관리 서버, 이전/새 CA 동시 신뢰와 이전 CA 제거를 검증한다. 배포 전에 각 후보 호스트의 실제 실행 계정으로 대상 연결을 확인한다.

## Cloud 구현 순서

| 단계 | 코드·운영 경로 | 완료 기준 |
| --- | --- | --- |
| 1 | `ApiServiceConfiguration`, `UnmanagedVMsManagerImpl`, 설치 스크립트 및 KVM 에이전트 | URL 해석과 CA 공급 계약을 확정한다. 새 에이전트와 구버전 에이전트의 기능 차이 및 배포 전 검증을 다룬다. |
| 2 | V2K/N2K 변환 명령·래퍼와 워커 선택 | 서명된 읽기 전용 HTTPS 사전 검증을 실제 워커 경로에서 실행한다. 실패 시 전송 또는 쓰기 단계로 진행하지 않고, 실패 유형과 조치 가능한 메시지를 반환한다. |
| 3 | `ImportVmTasksManagerImpl`, `InstanceVolumeImport.vue`, `ImportVmTasks.vue` | 실행 시작 응답과 작업의 최종 결과를 구분한다. 작업 ID·시도·workdir에 매칭되는 확정 상태로 관리 레코드와 UI를 갱신한다. 중복 조회, 같은 이름의 VM·재시도, 폴링/취소 경쟁, 호스트 재시작과 일시 단절을 검증한다. |
| 4 | NetBackup/Veeam의 호스트 등록·백업·복원 통지, FTCTL 원격 Mold API, CCM/CSI, SystemVM 및 설치·업그레이드·운영 도구 | 제공 패키지와 이미지에 실제로 포함된 호출자를 검색한다. 진입점, 담당 저장소, HTTP 호환 및 CA 공급 경로를 기록한다. 신뢰 설정을 적용한 뒤 기존 임시 정책을 단계적으로 전환한다. 외부 소비자는 담당 저장소 및 호환 버전으로 추적한다. |

V2K/N2K 워커의 상태·오류 형식 변경은 Tools와 함께 적용한다. 이전 버전은 필드 부재를 허용한다. 실제 활성 워커 대신 오래된 초기 진행 정보만 남은 경우에는 해당 시도의 확정 실패 증거가 있어야 `Failed`로 바꾼다. 기존 정체 작업은 같은 작업 디렉터리의 종료 기록과 자원 소유권을 확인한 후 표준 작업 API로 정정한다. 확정 실패 기록이 없는 작업과 실행 중인 작업을 일괄 정리하는 방식은 제외한다.

## 전환과 수용

1. Cloud의 [Kubernetes 신뢰 처리 #2239](https://github.com/ablecloud-team/ablestack-cloud/pull/2239)를 적용한 배포에서 CCM/CSI 인증서 경로를 회귀 검증한다. [백업 호스트의 HTTPS 전환 #2194](https://github.com/ablecloud-team/ablestack-cloud/pull/2194) 이후 설치된 구성을 점검하고, 대상에 CA를 공급한 다음 등록·백업·복원을 검증한다. 여러 사이트의 FTCTL 프로필은 사이트별 CA와 연결해 검증한다.
2. CI에서는 기본 HTTP, HTTPS 18443/443, 공인/사설 CA, 호스트명 불일치, 만료·체인 누락, 인증 실패, 연결 실패, 리다이렉트 및 CA 교체를 확인한다. Cloud 신규/기존 에이전트와 Tools 릴리즈 조합도 함께 검증한다. FTCTL 공통 경로 변경 시 기존 lifecycle 및 release tombstone 회귀를 포함한다.
3. 22.x에서 먼저 가용한 단일 워커로 TLS와 API를 확인한 뒤 복수 워커로 확대한다. 실제 UI에서 V2K/N2K 각각 준비부터 단계 전환·등록까지 수행한다. RBD·지원 파일 스토리지, 서명된 API 응답과 호스트 작업 기록, 진행률·실패 표시, 재개 시 중복 자원 부재를 확인한다.
4. 복구가 필요하면 호환되는 패키지·설정과 이전 신뢰 번들을 복원한다. HTTPS 검증 해제 또는 HTTP 자동 전환 없이 장애를 격리한다. 설치·업그레이드 시 영향 범위와 결과를 남긴 후 Epic을 닫는다.

## 운영 도구 인벤토리와 이번 구현

| 호출자 | HTTPS 신뢰 공급 | HTTP 호환 |
| --- | --- | --- |
| V2K/N2K Cloud 워커 | 관리 서버가 읽은 공개 Mold CA를 변환 명령으로 전달한다. 실제 HTTPS 요청에만 사용한다. | 기존 명시 URL과 서명 흐름을 유지한다. |
| NetBackup/Veeam 초기 구성·호스트 훅 | 승인된 PEM을 `MOLD_API_CA_FILE`로 지정한다. 새 작업 설정에 경로가 기록되며 기존 훅 설정에도 지정할 수 있다. CA를 배포한 뒤 기존 임시 설정을 전환한다. | HTTP에서는 CA 옵션을 적용하지 않는다. |
| 원격 Mold FTCTL 서비스 | Java HTTP 클라이언트의 관리 서버 JVM 신뢰 저장소에 사이트 CA를 공급한다. HTTP를 사용하는 기존 사이트 설정은 유지한다. | 현재 엔드포인트 설정을 사용한다. |
| Kubernetes CCM·CSI 및 SystemVM | 기존 Kubernetes·SystemVM의 Mold CA 생성·공급 경로를 기준으로 릴리즈와 교체를 별도 검증한다. | 기존 설정을 유지한다. |

이번 워커 방식은 호스트 전역 신뢰 저장소를 수정하지 않는다. Cloud와 Tools를 함께 갱신하기 어려운 구형 조합에서는 작업 전 운영자가 해당 워커에 승인된 CA를 구성했는지 확인한다. NetBackup/Veeam 운영 전환은 기존 작업에 대한 CA 배포와 백업·복원 회귀가 선행 조건이다.
