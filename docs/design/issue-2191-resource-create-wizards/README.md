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

[Kubernetes 클러스터 생성 마법사](../issue-2190-kubernetes-cluster-wizard/README.md)와 같은 1120px 최대 너비, 제목·닫기, 가로 단계 표시, 270px 우측 요약, 하단 버튼을 사용합니다. 상단 단계 표시, 입력·선택, 요약을 각각 독립적으로 스크롤합니다. 좁은 화면에서는 100px 안에서 단계 표시를 세로로 스크롤합니다. 입력·선택 아래의 접이식 요약도 펼친 상태에서 별도로 스크롤합니다. 구획 제목과 구분선은 Mold의 `network-form-group-label`과 같은 시각 기준을 적용합니다.

스크롤바는 기본 상태에서 숨깁니다. 단계 표시, 입력·선택, 요약, 네트워크 추가 대화상자 본문은 해당 영역을 실제 스크롤할 때만 표시하고, 마지막 스크롤 후 650ms가 지나면 다시 숨깁니다. 한 영역을 움직여도 다른 영역의 스크롤 위치와 제목·하단 버튼 위치를 유지합니다. 기존 Mold [스크롤 동작](../../../ui/src/utils/scrollActivity.js)과 같은 대기 시간을 사용합니다.

[ResourceCreateWizard.vue](../../../ui/src/views/compute/wizard/ResourceCreateWizard.vue)에서 기존 단계 이동·유효성 검사·요약·최종 작업 연결을 재사용합니다. 각 단계의 기존 ID를 아래처럼 묶어, 표시 조건과 검증을 추적할 수 있게 합니다. 기존 마지막 조건부 라이선스 단계는 항상 접근할 수 있는 검토에 포함하고, 라이선스가 있는 템플릿에서만 동의 입력을 표시합니다.

## 가상머신 생성

| 제안 단계 | 현재 단계 ID | 입력 구획 |
| --- | --- | --- |
| 기본 정보 | 0, 16 | Zone·Pod·클러스터·호스트, 소유권, 가상머신 정보, 키보드·수량·시작 |
| 이미지·컴퓨트 | 2, 3, 4 | 아키텍처·이미지와 실행 프로필, 컴퓨트 오퍼링·가변 CPU·메모리 |
| 스토리지 | 5, 6, 7, 8, 9 | 루트 디스크 조건, 데이터 디스크 또는 템플릿 다중 디스크 배치 |
| 네트워크·접속 | 10, 11, 12 | 네트워크 선택과 별도 생성, 기본 NIC의 IP·MAC, 보안 그룹, SSH 접속 |
| 고급 설정 | 13, 14, 15 | 부팅·머신·TPM, 운영 옵션·임대, 배치·백업, OVF·사용자 데이터, NIC·I/O |
| 검토 | 17 및 생성 확인 | 읽기 전용 입력 검토, 해당 라이선스와 소스 생성 동의 |

관리자 배치의 Zone·Pod·클러스터·호스트는 한 구획에 모두 표시합니다. 앞선 위치가 정해지면 그 범위의 하위 후보를 선택할 수 있고, 앞선 위치를 바꾸면 그에 종속된 값이 자동 배치로 돌아갑니다.

네트워크 생성은 기존 네트워크 선택 옆의 독립 버튼에서 시작합니다. 기존 생성 폼으로 연결하고, 생성 성공 후 현재 선택 범위에 새 네트워크를 반영합니다. 기본 NIC의 IP와 MAC 주소는 각각 입력하며 비어 있으면 자동 할당합니다. MAC 입력은 기존 형식 검증과 제출 경로를 사용합니다.

템플릿, ISO, 루트 볼륨, 스냅샷에 따라 기존 표시 조건을 적용합니다. 외부 하이퍼바이저, 다중 디스크 템플릿, 배치·백업 권한도 기존 스코프를 사용합니다. 스토리지 풀의 대상 후보는 소스 종류, Zone, 오퍼링 및 현행 권한을 조합하여 결정합니다.

[배치 위치 선택](previews/light-1440-vm-placement-selected.png) · [네트워크 추가](previews/light-1440-vm-network-add.png) · [네트워크 선택과 MAC 주소](previews/dark-1440-vm-network-created.png) · [현재 화면 코드](../../../ui/src/views/compute/DeployVM.vue)

## 오토스케일 VM 그룹 생성

| 제안 단계 | 현재 단계 ID | 입력 구획 |
| --- | --- | --- |
| 기본 정보 | 0, 13 | Zone·그룹 이름, 최소·최대 수, 점검 주기·삭제 유예 |
| 이미지·컴퓨트 | 1, 2, 3 | 아키텍처·템플릿, 컴퓨트 오퍼링 및 가변 자원 |
| 스토리지 | 15, 4, 5 | 루트와 데이터 오퍼링·저장 위치·용량, 다중 디스크 매핑 |
| 네트워크·LB | 6, 7, 8 | 네트워크, 로드밸런서 규칙·공급자 입력, 보안 그룹 |
| 확장 정책 | 10 | 확장 조건식, 판정 기간·대기 시간, 확장 정책과 조건의 추가·제거 |
| 축소 정책 | 11 | 축소 조건식, 판정 기간·대기 시간, 축소 정책과 조건의 추가·제거 |
| 고급 설정 | 9, 12 | 접속 키·Affinity, OVF·사용자 데이터 |
| 검토 | 14 및 생성 작업 | 그룹 한도·정책·연결 검토, 해당 라이선스, 기존 작업 진행과 복구 |

다음 단계로 이동할 때 해당 방향의 정책을 검사하고, 검토에서 두 방향을 함께 확인합니다. 판정 기간은 설정된 점검 주기 이상으로 검사합니다. 최소·최대 값, 정책별 조건 누락, 네트워크와 로드밸런서 지원 범위, NetScaler 전용 사용자 및 스토리지 호환 조건을 기존 코드에서 확인합니다. 생성 단계의 중복 방지, 재시도, 상태 확인과 정리 동작을 유지합니다.

[라이트 확장 정책](previews/light-1440-autoscale-scale-up.png) · [다크 확장 정책](previews/dark-1440-autoscale-scale-up.png) · [라이트 축소 정책](previews/light-1440-autoscale-scale-down.png) · [다크 축소 정책](previews/dark-1440-autoscale-scale-down.png) · [현재 화면 코드](../../../ui/src/views/compute/CreateAutoScaleVmGroup.vue)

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

## 공통 스토리지 풀 표시

루트 및 데이터 디스크에서 풀을 선택할 때 스토리지 이름, 전체 용량, 할당량, 남은 용량을 같은 행에 표시합니다. 데스크톱의 열과 모바일의 풀별 값 묶음은 같은 순서를 사용합니다. 다중 디스크는 디스크별 선택을 유지합니다. 자동 선택은 풀 후보와 함께 표시합니다.

전체 용량은 `disksizetotal`, 할당량은 예약 및 템플릿 비용을 포함한 `disksizeallocated`, 남은 용량은 배포 정책의 추가 할당 가능량인 `allocationavailable`을 사용합니다. GiB·TiB 단위를 공통 적용하고, 조회된 값이 없으면 `—`로 표시합니다. 후보 범위와 선택 가능 여부는 기존 배치·호환성·용량 검사 결과를 따릅니다.

VM과 오토스케일은 [공통 배치 스토리지 선택 컴포넌트](../../../ui/src/views/compute/wizard/DeploymentStorageSelection.vue)를 재사용합니다. VNF는 해당 UI가 신규 도입되는 범위이므로 VNF 템플릿·오퍼링으로 후보를 조회하고, 선택값을 기존 VNF 배포 경로에 전달·검증하는 연동을 구현 단계에서 확인합니다.

[가상머신 라이트](previews/light-1440-vm-storage.png) · [오토스케일 다크](previews/dark-1440-autoscale-storage.png) · [VNF 모바일 다크](previews/dark-390-vnf-storage.png)

## 검증 범위

- Chromium에서 가상머신 6개, 오토스케일 8개, VNF 6개 제안 단계를 라이트·다크와 1440px·390px에서 총 80개 기본 단계 화면으로 검증했습니다. 가로 넘침, 제목·버튼 위치, 본문 스크롤, 구획과 라벨의 대비를 확인했습니다.
- VM 소스 전환과 입력 보존, 오토스케일 최소·최대와 정책·조건 추가 및 제거, VNF의 직접 NIC 매핑·중복 오류, 관리 CIDR과 라이선스 필수 동작을 예시 데이터로 확인했습니다.
- 4개 테마·너비 조합 모두에서 VM 배치 연동, 네트워크 추가·취소와 MAC 검증을 시험했습니다. 3개 마법사에서 용량 열 또는 모바일 용량 묶음, 풀 선택 유지, 검토 표시를 확인했습니다.
- 라이트·다크의 1440px에서 입력·선택과 우측 요약, 768px에서 단계 가로 스크롤, 390px에서 단계·입력·요약의 세로 스크롤이 독립적인지 확인했습니다. 제목·하단 버튼과 다른 영역의 스크롤 위치가 유지되고, 스크롤한 영역의 스크롤바만 잠시 표시됩니다.
- 구현 시 권한과 기능 플래그, 앞 단계 변경에 따른 선택 범위 및 필드 재검증, 기존 API 및 생성 작업의 성공·실패·복구를 별도로 확인합니다.
