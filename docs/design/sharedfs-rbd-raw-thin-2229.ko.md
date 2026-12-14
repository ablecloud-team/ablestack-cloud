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

# SharedFS 스토리지 할당 정책과 Diplo 호환 설계

관련 이슈 [#2229](https://github.com/ablecloud-team/ablestack-cloud/issues/2229)

## 코드에서 확인한 거부 경로

| 단계 | 현재 검사 |
| --- | --- |
| ROOT 오퍼링 선택·생성 | 목록과 생성 사전 검사가 `creationOfferingEligibility`를 공유합니다. 명시적 `off`와 레거시 `THIN`을 각각 `ROOT_POLICY_THIN`으로 거부합니다. [ROOT 자격 검사](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/plugins/storage/sharedfs/storagevm/src/main/java/org/apache/cloudstack/storage/sharedfs/lifecycle/StorageVmSharedFSLifeCycle.java#L234-L257) · [생성 사전 검증](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/plugins/storage/sharedfs/storagevm/src/main/java/org/apache/cloudstack/storage/sharedfs/lifecycle/StorageVmSharedFSLifeCycle.java#L300-L320) |
| DATA 사전 검사 | 전용 컴퓨트 템플릿 생성 시 신규 DATA 오퍼링과 기존 DATA 볼륨에 `requireSparseAllocation`을 적용합니다. [DATA 사전 검사](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/server/src/main/java/org/apache/cloudstack/storage/sharedfs/SharedFSServiceImpl.java#L602-L623) |
| VM 기동 후 검증 | `verifyPreparedVm`이 전용 컴퓨트 템플릿 VM에 연결된 모든 볼륨을 `SPARSE`·`FAT`로 제한합니다. [기동 후 검증](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/server/src/main/java/org/apache/cloudstack/storage/sharedfs/SharedFSComputeCoordinator.java#L525-L542) |
| 온라인 확장 | 상태 조회와 실행이 공유하는 `context`에서 현재 ROOT를 `SPARSE`·`FAT`로 제한합니다. [확장 사전 검사](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/server/src/main/java/org/apache/cloudstack/storage/sharedfs/SharedFSComputeCoordinator.java#L195-L217) |

## 호환 기준

- **Diplo 호환**은 명시적 할당 계약이 없는 레거시 ROOT·DATA의 `SPARSE`·`FAT`만 허용합니다. 각 백엔드의 레거시 제약도 적용합니다.
- **Europa 호환**은 RBD·GFS2의 유효한 명시적 할당 계약에 대해 이미지 형식, 할당 정책, 실제 풀과 작업별 기존 지원 조건을 확인합니다. 명시적 `off`도 호환용 필드에는 `THIN`으로 저장되므로 계약의 형식과 정책으로 판정합니다. 손상되거나 불완전한 계약은 오류로 처리합니다. [계약 해석](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/api/src/main/java/com/cloud/storage/VolumeAllocationPolicy.java#L89-L117)

| 백엔드 | 신규 볼륨 생성·템플릿 복사에서 지원하는 조합 |
| --- | --- |
| RBD | `RAW/off`, `RAW/full` |
| GFS2 | `RAW/off`, `RAW/falloc`, `RAW/full`, `QCOW2/metadata`, `QCOW2/falloc`, `QCOW2/full` |

기존 볼륨 재사용은 실제 풀, 이미지 형식, 원래 작업의 할당 증적을 확인합니다. 예를 들어 GFS2의 `QCOW2/off`는 기존 가져오기 경로에서 검증된 볼륨으로 재사용할 수 있으며 신규 생성 제한은 유지합니다. 그 외 백엔드와 미지원 조합에는 기존 제약을 적용합니다. [공통 작업별 계약](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/api/src/main/java/com/cloud/storage/VolumeAllocationPolicy.java#L160-L191) · [GFS2 생성 정책](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/plugins/hypervisors/kvm/src/main/java/com/cloud/hypervisor/kvm/storage/Gfs2VolumeAllocation.java#L129-L135) · [가져오기 계약](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/api/src/main/java/com/cloud/storage/VolumeAllocationImport.java#L58-L65)

## 개선 설계

1. **공통 자격 판정**
   판정에 레거시 프로비저닝 값, 명시적 할당 계약, 풀, 요청 작업을 전달합니다. 생성 전에는 디스크 오퍼링의 계약과 요청한 풀의 기존 에이전트 기능을 검사합니다. 할당 후에는 ROOT·DATA 볼륨에 기록된 불변 계약과 실제 풀, 이미지 형식 및 기존 작업의 증적을 대조합니다. 신규 생성이나 복사 기준과 기존 볼륨 재사용 기준을 해당 작업에 맞춰 호출합니다.
2. **ROOT 오퍼링과 배치**
   목록과 생성이 같은 판정 기준을 사용합니다. 기존 `VolumeAllocationService`로 실제 후보 풀을 지정해 검사하고 Zone, 태그, 스토리지 범위, 접근 가능한 KVM 호스트와 템플릿 제약을 적용합니다. ROOT의 후보 집합을 최초 배치와 재시도에 전달해 실제 저장 작업 전에 다시 확인합니다. RBD로 배치가 제한된 요청은 검증되지 않은 풀이나 다른 백엔드로 우회하지 않습니다. 권한, ROOT 크기 및 기존 스케줄링 제약을 유지합니다. [풀·에이전트 검사](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/server/src/main/java/com/cloud/storage/VolumeAllocationManagerImpl.java#L185-L259)
3. **DATA 사전 검사**
   신규 DATA는 `diskofferingid`의 계약을 요청한 `storageid`에 대해 검사합니다. 기존 DATA는 볼륨의 실제 풀과 증적을 사용하며 소유권, Ready 상태, 부착·참조 여부, VM 배치 위치 검증을 유지합니다. 재시도와 실제 연결 직전에도 적용 대상이 바뀌지 않았는지 확인합니다. [기존 DATA 검사](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/server/src/main/java/org/apache/cloudstack/storage/sharedfs/SharedFSServiceImpl.java#L684-L726)
4. **VM 기동 후 검증**
   파일시스템 준비 전 실제 ROOT와 신규 DATA를 검사합니다. 재사용 DATA는 실제 부착 시점에 검증합니다. 전용 컴퓨트 템플릿의 템플릿 정체성, 동적 확장 프로필 및 호스트·게스트 검증을 유지합니다. [서비스 VM 기동과 DATA 연결](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/server/src/main/java/org/apache/cloudstack/storage/sharedfs/SharedFSServiceImpl.java#L923-L959)
5. **온라인 확장 검사**
   `context`의 ROOT 프로비저닝 검사를 공통 판정으로 교체합니다. 현재 ROOT와 풀, 형식, 할당 계약을 기준으로 상태 조회, 계획, 실행에서 같은 결과를 사용합니다. 기존 ROOT 식별자와 할당 계약이 계획·실행 사이에 바뀌면 다시 계획을 요구합니다. CPU·메모리 한도, 오퍼링 일치, 템플릿과 호스트 조건을 유지합니다. [확장 계획과 오퍼링 검사](https://github.com/ablecloud-team/ablestack-cloud/blob/20179fc8807bbec777887ea82098c0404cd95c6c/server/src/main/java/org/apache/cloudstack/storage/sharedfs/SharedFSComputeCoordinator.java#L242-L284)
6. **오류와 실패 복구**
   ROOT 후보 없음은 `ROOT_POLICY_UNAVAILABLE`과 `serviceofferingid`를 사용합니다. DATA와 확장은 기존 오류 코드 또는 기존 응답 구조에서 거부된 볼륨 역할과 적용된 정책을 알 수 있게 합니다. 생성 실패 및 재시도에서는 기존 복구 절차를 사용하고 재사용 DATA의 소유권과 내용을 보존합니다.

## 인수 조건

| 시나리오 | 기대 결과 |
| --- | --- |
| Diplo 호환 | 할당 계약이 없는 `SPARSE`·`FAT` ROOT 및 신규·재사용 DATA가 해당 백엔드의 기존 조건을 충족하면 통과합니다. 레거시 `THIN`은 거부되며 RBD의 레거시 `SPARSE`·`FAT` 제한도 유지됩니다. |
| Europa RBD·GFS2의 지원 조합 전체 | 위 표의 각 지원 조합을 ROOT와 신규 DATA에 적용해 기본 SystemVM 및 전용 컴퓨트 템플릿에서 생성 완료를 확인합니다. 기존 DATA 재사용은 원래 지원 작업의 증적을 바탕으로 검증합니다. 전용 컴퓨트 템플릿에서는 VM 기동 후 검증과 온라인 CPU·메모리 확장 상태 조회·계획·실행까지 통과합니다. RBD `RAW/off`는 실제 풀과 `rbd-thin` 증적으로 확인합니다. |
| 지원하지 않는 형식·할당 조합과 다른 백엔드 | RBD `QCOW2`·`RAW/falloc`, 공통 `RAW/metadata`, 신규 생성의 `QCOW2/off`, 미지원 풀·작업은 기존 제약대로 처리합니다. 손상된 계약과 형식·풀·증적이 불일치하는 기존 볼륨은 거부합니다. |
| RBD와 GFS2가 혼합된 Zone | ROOT와 DATA가 각각 지원 조건을 충족하는 풀에 배치됩니다. RBD로 배치가 제한된 ROOT는 RBD가 없어지면 GFS2로 우회하지 않습니다. 선택한 DATA 풀과 기존 DATA 볼륨의 위치 제약도 유지됩니다. |
| 풀 장애·태그 불일치·에이전트 기능 미지원 | 목록에서 선택 불가 사유를 표시하고 직접 생성 API도 일관되게 거부합니다. 조회와 배치 사이에 조건이 바뀌면 적합한 후보를 다시 확인합니다. 실패 및 재시도에서 생성 요청이 소유한 자원만 기존 복구 절차의 대상이 됩니다. |

서버 자격 판정과 배치 테스트에서 지원 조합과 거부 조합을 표로 검증합니다. 실제 RBD·GFS2 시험에서는 Mold 목록과 직접 API 결과, 실제 ROOT·DATA 배치와 증적, 전용 템플릿 기동 및 온라인 확장을 대조합니다.
