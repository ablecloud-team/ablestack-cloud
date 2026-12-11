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

# 쿠버네티스 클러스터 생성 마법사 내부 입력 재배치

[이슈 #2190](https://github.com/ablecloud-team/ablestack-cloud/issues/2190)와 [PR #2189](https://github.com/ablecloud-team/ablestack-cloud/pull/2189)의 설계 검토 자료입니다.

[단계별 목업](index.html)을 로컬 브라우저로 열어 클러스터 유형을 선택합니다. 기존 마법사와 같은 다음·이전 버튼으로 진행합니다. 상단의 라이트·다크 버튼은 목업 검토용입니다.

## 유지하는 레이아웃과 스타일

31번 클러스터의 현재 마법사를 기준으로 대화상자 너비, 제목과 닫기, 넓은 화면의 가로 단계 표시, 우측 클러스터 요약, 본문 스크롤, 하단 버튼 위치를 유지합니다. 좁은 화면에서는 기존 세로 단계 표시와 본문 아래 접이식 요약을 사용합니다. 입력 칸, 선택 버튼, 스위치, 메시지의 스타일은 현재 Mold 대화상자 색과 크기를 따릅니다.

설계 변경은 각 단계의 본문에서 관련 입력을 묶고 순서를 정리하는 범위입니다. 구획 제목과 구분선은 Mold의 기존 `network-form-group-label` 스타일을 따릅니다. 기존 관리 유형, 단계명과 단계 수, 검토·등록·외부 VM 연결 흐름을 유지합니다.

## Mold 관리형

| 기존 단계 | 내부 입력 정리 |
| --- | --- |
| 기본 정보 | 관리 유형 선택을 위에 두고 클러스터 이름·설명, 위치·소유권, 하이퍼바이저·버전을 각각 묶습니다. |
| 노드·스토리지 | 기본 컴퓨트와 루트 디스크, 노드 수와 고가용성, 역할별 고급 설정, 스토리지 배치 조건을 구분합니다. HA 스위치와 컨트롤 노드 수를 같은 구획에 배치합니다. 컨트롤·워커·etcd의 개별 오퍼링·템플릿은 역할별로 모읍니다. |
| 네트워크·역할 | 노드 네트워크와 조건부 AS 번호, SSH 키 쌍과 조건부 외부 로드밸런서 IP, 역할별 Affinity 그룹을 각각 묶습니다. |
| 선택 구성 | CNI 변수와 미리보기, CSI, 프라이빗 레지스트리 설정을 나눕니다. 기존 고급 모드·권한·기능 플래그를 적용합니다. |
| 검토 | 기존 읽기 전용 검토표 안에서 값을 목적별로 묶습니다. 오른쪽 요약과 이전 버튼을 유지합니다. |

HA를 지원하는 버전에서만 활성화할 수 있습니다. 관련 필드를 옮길 때 단계별 검증도 함께 옮깁니다. 외부 로드밸런서 IP와 AS 번호는 기존 Zone·동적 라우팅·자동 네트워크 조건을 적용합니다. 스토리지 사전 점검은 기존 오퍼링과 네트워크 변경 시점에 갱신합니다.

![Mold 관리형 라이트 기본 정보](previews/managed-basic-light.png)

![Mold 관리형 다크 노드·스토리지](previews/managed-nodes-dark.png)

## 외부 관리형

| 기존 단계 | 내부 입력 정리 |
| --- | --- |
| 기본 정보 | 관리 유형 선택과 등록 안내 다음에 이름·설명, Zone·소유권을 나눕니다. |
| 선택 정보·VM 연결 | 네트워크를 연결 범위에, 버전과 SSH 키 쌍을 선택 정보에 둡니다. 등록 후 기존 VM 연결 체크박스는 같은 단계 안에서 독립 구획으로 묶습니다. Edge Zone의 필수 사유와 검증 오류는 네트워크 아래에 표시합니다. |
| 검토 | 등록 정보와 선택 항목, 등록 후 연결 여부를 확인합니다. |
| 등록 후 기존 VM 연결 | 등록 성공 후 기존 연결 폼에서 노드 역할과 VM 선택 표를 구분합니다. 연결을 완료하거나 나중에 진행할 수 있습니다. |

기존 `createKubernetesCluster`의 관리 유형과 요청 파라미터를 유지합니다. 외부 운영자가 쿠버네티스 설치·조인·Ready 확인을 수행하며, Mold의 기존 VM 연결은 등록 후 `addVirtualMachinesToKubernetesCluster`로 처리합니다.

![외부 관리형 라이트 기존 VM 연결](previews/external-vm-link-light.png)

![외부 관리형 다크 좁은 화면](previews/external-network-dark-mobile.png)

## 목업 검증

- 라이트·다크 모드의 1440px·390px에서 각 14개 화면 상태를 확인했습니다. 31번에서 읽은 대화상자, 단계 표시, 본문과 하단 버튼의 배치 기준을 목업과 대조했습니다.
- 본문을 스크롤해도 제목과 하단 버튼의 위치를 유지하고, 오른쪽 데스크톱 요약과 모바일 접이식 요약이 기존 위치에 표시되는지 확인했습니다.
- HA, 고급 역할별 입력, 이전 단계 복귀, Edge Zone 필수 오류 표시·해제, 등록 후 VM 연결과 나중에 연결을 예시 데이터로 검증했습니다.

구현 시 [CreateKubernetesCluster](../../../ui/src/views/compute/CreateKubernetesCluster.vue), [ExternalKubernetesCluster](../../../ui/src/views/compute/ExternalKubernetesCluster.vue), [ExternalKubernetesNodes](../../../ui/src/views/compute/ExternalKubernetesNodes.vue)와 [기존 대화상자 스타일](../../../ui/src/style/components/view/mold-dialog.less)을 기준으로 내부 섹션만 변경합니다.
