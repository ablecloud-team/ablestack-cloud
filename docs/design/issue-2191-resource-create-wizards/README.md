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

# Mold 생성 마법사의 단계와 입력 구획 정리

[설계 이슈 #2191](https://github.com/ablecloud-team/ablestack-cloud/issues/2191) · [기준 PR #2189](https://github.com/ablecloud-team/ablestack-cloud/pull/2189)

[index.html](index.html)을 브라우저에서 엽니다. 상단에서 마법사와 라이트·다크를 선택하고, 다음·뒤로 또는 단계 이름으로 이동합니다. 각 마법사는 예시 입력을 따로 유지합니다. 마지막 버튼은 목업 안에서 입력 검토를 완료합니다.

## 대화상자 틀

[Kubernetes 클러스터 생성 마법사](../issue-2190-kubernetes-cluster-wizard/README.md)와 같은 1120px 최대 너비, 제목·닫기, 가로 단계 표시, 270px 우측 요약, 공용 본문 스크롤, 하단 버튼을 사용합니다. 좁은 화면에서는 100px 안에서 단계 표시를 세로로 스크롤하고 본문 아래에서 접이식 요약을 엽니다. 구획 제목과 구분선은 Mold의 `network-form-group-label`과 같은 시각 기준을 적용합니다.

[ResourceCreateWizard.vue](../../../ui/src/views/compute/wizard/ResourceCreateWizard.vue)에서 기존 단계 이동·유효성 검사·요약·최종 작업 연결을 재사용합니다. 각 단계의 기존 ID를 아래처럼 묶어, 표시 조건과 검증을 추적할 수 있게 합니다. 기존 마지막 조건부 라이선스 단계는 항상 접근할 수 있는 검토에 포함하고, 라이선스가 있는 템플릿에서만 동의 입력을 표시합니다.

## 가상머신 생성

| 제안 단계 | 현재 단계 ID | 입력 구획 |
| --- | --- | --- |
| 기본 정보 | 0, 16 | 소유권과 위치, 가상머신 정보, 키보드·수량·시작 |
| 이미지·컴퓨트 | 2, 3, 4 | 아키텍처·이미지와 실행 프로필, 컴퓨트 오퍼링·가변 CPU·메모리 |
| 스토리지 | 5, 6, 7, 8, 9 | 루트 디스크 조건, 데이터 디스크 또는 템플릿 다중 디스크 배치 |
| 네트워크·접속 | 10, 11, 12 | 기본 네트워크와 NIC, 보안 그룹, SSH 접속 |
| 고급 설정 | 13, 14, 15 | 부팅·머신·TPM, 운영 옵션·임대, 배치·백업, OVF·사용자 데이터, NIC·I/O |
| 검토 | 17 및 생성 확인 | 읽기 전용 입력 검토, 해당 라이선스와 소스 생성 동의 |

템플릿, ISO, 루트 볼륨, 스냅샷에 따라 기존 표시 조건을 적용합니다. 외부 하이퍼바이저, 다중 디스크 템플릿, 배치·백업 권한도 기존 스코프를 사용합니다. 스토리지 풀의 대상 후보는 소스 종류, Zone, 오퍼링 및 현행 권한을 조합하여 결정합니다.

[라이트 이미지·컴퓨트](previews/light-1440-vm-image.png) · [다크 이미지·컴퓨트](previews/dark-1440-vm-image.png) · [현재 화면 코드](../../../ui/src/views/compute/DeployVM.vue)

## 오토스케일 VM 그룹 생성

| 제안 단계 | 현재 단계 ID | 입력 구획 |
| --- | --- | --- |
| 기본 정보 | 0, 13 | Zone·그룹 이름, 최소·최대 수, 점검 주기·삭제 유예 |
| 이미지·컴퓨트 | 1, 2, 3 | 아키텍처·템플릿, 컴퓨트 오퍼링 및 가변 자원 |
| 스토리지 | 15, 4, 5 | 루트와 데이터 오퍼링·저장 위치·용량, 다중 디스크 매핑 |
| 네트워크·LB | 6, 7, 8 | 네트워크, 로드밸런서 규칙·공급자 입력, 보안 그룹 |
| 확장 정책 | 10, 11 | 확장·축소 별 조건식, 판정 기간·대기 시간, 정책과 조건의 추가·제거 |
| 고급 설정 | 9, 12 | 접속 키·Affinity, OVF·사용자 데이터 |
| 검토 | 14 및 생성 작업 | 그룹 한도·정책·연결 검토, 해당 라이선스, 기존 작업 진행과 복구 |

판정 기간은 설정된 점검 주기 이상으로 검사합니다. 최소·최대 값, 정책별 조건 누락, 네트워크와 로드밸런서 지원 범위, NetScaler 전용 사용자 및 스토리지 호환 조건을 기존 코드에서 확인합니다. 생성 단계의 중복 방지, 재시도, 상태 확인과 정리 동작을 유지합니다.

[라이트 확장 정책](previews/light-1440-autoscale-policy.png) · [다크 확장 정책](previews/dark-1440-autoscale-policy.png) · [현재 화면 코드](../../../ui/src/views/compute/CreateAutoScaleVmGroup.vue)

## VNF 어플라이언스 추가

| 제안 단계 | 현재 단계 ID | 입력 구획 |
| --- | --- | --- |
| 기본 정보 | 0, 11 | 배포 위치, 어플라이언스 이름·그룹, 키보드 및 시작 여부 |
| 이미지·컴퓨트 | 1, 2, 3 | 아키텍처·템플릿, 컴퓨트 오퍼링·가변 자원 |
| 스토리지 | 2의 루트 크기 입력, 4, 5 | 템플릿 루트 디스크·허용된 크기 변경, 데이터 디스크 매핑 |
| 네트워크·NIC | 6, 7, 8 | 템플릿 NIC의 네트워크 할당, VNF NIC 매핑, 관리 NIC·접근 CIDR, 보안 그룹 |
| 고급 설정 | 9, 10 | 부팅·동적 확장, SSH·Affinity, OVF·사용자 데이터, NIC·I/O |
| 검토 | 12 및 배포 작업 | 읽기 전용 입력 검토, 해당 라이선스 및 기존 배포 작업 |

템플릿 NIC가 있는 경우 장치별 할당을 표시합니다. 관리 접근 CIDR은 기존 조건을 충족하는 관리 NIC가 있고 관리 구성을 켠 경우에 표시합니다. 템플릿 디스크의 고정 여부와 지원되는 네트워크·보안 그룹을 현재와 동일하게 처리합니다.

[라이트 네트워크·NIC](previews/light-1440-vnf-network.png) · [다크 네트워크·NIC](previews/dark-1440-vnf-network.png) · [현재 화면 코드](../../../ui/src/views/compute/DeployVnfAppliance.vue)

## 검증 범위

- Chromium에서 가상머신 6개, 오토스케일 7개, VNF 6개 제안 단계를 라이트·다크와 1440px·390px에서 총 76개 화면으로 검증했습니다. 가로 넘침, 제목·버튼 위치, 본문 스크롤, 구획과 라벨의 대비를 확인했습니다.
- VM 소스 전환과 입력 보존, 오토스케일 최소·최대와 정책·조건 추가 및 제거, VNF의 직접 NIC 매핑·중복 오류, 관리 CIDR과 라이선스 필수 동작을 예시 데이터로 확인했습니다.
- 구현 시 권한과 기능 플래그, 앞 단계 변경에 따른 선택 범위 및 필드 재검증, 기존 API 및 생성 작업의 성공·실패·복구를 별도로 확인합니다.
