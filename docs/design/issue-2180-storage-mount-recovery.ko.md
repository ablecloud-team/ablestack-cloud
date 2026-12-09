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

# 보조 NFS 마운트 자동 복구와 GFS2 배치 보호

[이슈 #2180](https://github.com/ablecloud-team/ablestack-cloud/issues/2180)

## 배경과 재현 근거

- 31번 테스트 클러스터에서 2026-12-05 13:23 KST에 2차 스토리지 NFS 서버가 응답하지 않았다. 세 KVM 호스트의 HangCTL이 Tools ISO용 마운트를 강제 해제한 사실을 `storage.nfs.force_unmount`에서 확인했다.
- 서버가 복구된 뒤에도 ISO용 libvirt `netfs` 풀은 `active`였고 실제 마운트는 없었다. `R10-Sparse`는 12월 8~9일 세 호스트에서 같은 오류로 시작에 실패했다. 최근 요청은 `job-29824`이고 Agent의 `mountpoint` 종료 코드는 `32`였다.
- 같은 시점에 VM ROOT가 있는 기본 스토리지 `/mnt/glue-gfs`는 세 호스트에서 정상 마운트 상태였다. 이 풀은 Mold의 `SharedMountPoint`, libvirt의 `dir`, Pacemaker의 `glue-gfs` Filesystem 리소스로 확인됐다. libvirt 풀의 활성 상태만으로 실제 GFS2 마운트를 보장할 수 없다.

## 범위와 담당 계층

| 스토리지 | 마운트 담당 | Mold에서 할 일 |
| --- | --- | --- |
| KVM 호스트가 사용하는 보조 스토리지 NFS | Mold Agent와 libvirt | 실제 마운트가 사라진 상태를 복구하고 원 요청 재개 |
| Pacemaker 관리형 GFS2 기본 스토리지 | Pacemaker의 DLM, 공유 LV, Filesystem 리소스 | 호스트별 가용성 확인, 신규 배치 및 대상 호스트 실행 차단, 정상 확인 후 재편입 |

릴리즈 범위는 Mold의 관리 서버와 KVM Agent다. HangCTL 강제 해제 정책 변경은 #2122와 연계하는 별도 후속 범위로 둔다. 기존 VM의 실행 상태와 이미 진행 중인 작업은 이 변경 때문에 재시작하거나 강제 중단하지 않는다.

## 1. 보조 NFS 자동 복구

1. `KVMStoragePoolManager#getStoragePoolByURI`에서 사용하는 보조 NFS 조회·생성 경로를 수정한다. `LibvirtStorageAdaptor`에서 풀을 반환하기 전에 Agent와 동일한 마운트 네임스페이스의 mountinfo로 정확한 대상 경로, NFS 유형, 원본 서버와 export를 검증한다. 이미 일치하는 마운트는 즉시 재사용하고, 다른 원본이나 파일시스템이 붙어 있으면 해당 마운트와 풀을 조작하지 않고 오류를 반환한다.
2. `active`인데 대상 마운트가 없으면 호스트·풀별 기존 잠금으로 복구 요청을 직렬화하고 잠금 안에서 상태를 다시 확인한다. Agent가 보유한 풀 정의 및 관리 서버에서 받은 신뢰 가능한 NFS 사양으로 기존 UUID, 대상 경로, 서버, export, 포트, 옵션을 유지한다. 대상은 심볼릭 링크가 없는 비어 있는 마운트 디렉터리인지 확인한다.
3. 기존 풀이 없거나 비활성 상태면 기존 libvirt 생성·활성화 경로를 재사용한다. 기존 풀이 활성 상태로 남아 있으면 풀을 유지한 채 정확한 기존 위치에 동일한 export를 다시 마운트하고 풀 정보를 갱신한다. 실행 VM, 활성 스토리지 작업, 열린 파일의 사용 여부를 배제할 수 없는 풀은 강제 해제하거나 파괴하지 않는다. 새 요청의 접근 경로가 복구돼도 기존 QEMU 프로세스가 이미 열어 둔 파일의 I/O 복구까지 보장하지 않는다.
4. 재마운트 후 실제 마운트의 원본을 다시 대조하고 요청 대상 파일에 대한 제한 시간 내 읽기 확인을 통과하면 원래 시작·스토리지 요청을 계속한다. 가용성 확인과 마운트 시도에 시간 예산을 적용하고, 실패하면 같은 호스트·풀에 짧은 재시도 제한을 둔다. 활성 시도가 남아 있으면 중복 작업을 시작하지 않는다. 실패 경로는 참조 카운트를 원상복구하며, 복구 검증을 통과하기 전에는 새 사용 참조를 확정하지 않는다.
5. 관리 서버는 `ISO에 접근할 수 없음`, `NFS 서버 응답 없음`, `예상 경로에 다른 파일시스템이 마운트됨`처럼 조치 가능한 원인을 비동기 작업에 전달한다. 호스트·풀·사유를 Agent 로그와 작업 로그에서 연결할 수 있게 한다. 자격 증명이 들어간 옵션은 기록하지 않는다.

## 2. GFS2 호스트별 배치 차단

1. `SharedMountPoint`만으로 GFS2를 판정하지 않는다. Pacemaker 관리형 GFS2 풀의 유형과 기대 파일시스템 UUID를 풀 설정에 명시하고, 기존 구성의 초기값은 정상 마운트가 검증된 호스트에서 읽어 채운다. 이미 GFS2로 식별한 풀에는 이후 마운트 누락이나 Agent 재접속이 있어도 식별 정보를 유지한다. 풀 UUID와 GFS2 파일시스템 UUID는 별개 필드로 취급한다.
2. KVM Agent가 정확한 경로에 기대 UUID의 GFS2가 읽기·쓰기로 마운트돼 있는지 확인한다. 마운트가 벗겨져 로컬 디렉터리가 드러난 경우, 다른 유형 또는 장치, 읽기 전용, I/O 오류나 확인 시간 초과는 사용 불가로 보고한다. 마운트 정보 조회와 GFS2 메타데이터 읽기 확인을 별도의 제한된 작업에서 수행하고, I/O가 끝나지 않은 호스트·풀에는 중복 확인을 쌓지 않는다. 검증 과정은 마운트 상태를 변경하지 않는다.
3. 관리 서버는 전체 풀 상태와 별개로 `(poolId, hostId)`별 상태와 관측 시각을 유지한다. `StoragePoolHostDao`의 연결 정보는 그대로 두고 호스트별 Agent 확인 결과를 별도로 저장한다. 풀 단위 용량 수집 결과로 대체하지 않는다. Agent 연결 세대와 관측 순서로 늦게 도착한 이전 응답을 무시한다. 관리 서버는 현재 Agent 연결을 통해 여러 풀의 검증 결과를 호스트 단위로 요청하고, 배치 루프는 저장된 확인값을 조회한다. 정기 확인은 초기 설계 기준 10초 간격과 30초 유효기간으로 잡고, 연결 종료·재접속·기간 만료 시 새 확인값 전까지 미확인으로 처리한다.
4. `DeploymentPlanningManagerImpl`의 호스트·볼륨 풀 조합 확인 뒤에 가용성 조건을 추가한다. VM 자동 시작·배포·재시작, 계획된 마이그레이션 대상, 볼륨 생성·복사 등은 대상 GFS2 풀을 실제 사용할 수 있는 호스트만 선택한다. 지정 호스트와 별도 볼륨 작업도 같은 판단을 거친다. 한 호스트에서만 비정상이면 해당 호스트·풀 조합만 제외하고, 다른 스토리지에 의존하는 작업과 정상 호스트의 작업은 계속한다. 적합한 호스트가 없으면 어느 풀의 마운트를 확인해야 하는지 작업 오류에 표시한다.
5. 계획과 실행 사이에 마운트가 사라질 수 있으므로 KVM Agent에서 디스크를 열거나 대상 파일을 만들기 직전에 같은 검사를 수행한다. 비정상이면 디스크 시작이나 쓰기 전에 실패를 반환하고, 다른 건강한 후보가 있으면 기존 재배치 경로를 이용한다. GFS2 볼륨 할당의 기존 파일시스템 검사는 재사용할 수 있다. Pacemaker 복구 뒤 정상 관측이 새로 수신되면 수동 DB 변경 없이 해당 호스트·풀 조합을 다시 사용한다.
6. 롤링 배포에서는 Agent 보고 기능을 먼저 배포한 뒤 관리 서버의 배치 차단을 활성화한다. 정책 활성화 후 알려진 GFS2 풀에서 보고가 빠진 호스트는 대상에서 제외한다. NFS 기본 스토리지, RBD, Local, GFS2가 아닌 `SharedMountPoint`에는 이 GFS2 정책을 적용하지 않는다.

## 적용 방법

KVM Agent와 관리 서버 모듈을 순서대로 배포한 뒤, 대상 기본 스토리지의 모든 호스트에서 마운트 지점과 GFS2 파일시스템 UUID를 비교한다. 값이 일치하는 Pacemaker 관리형 풀만 `updateStoragePool`로 등록한다. 예를 들어 `details[0].gfs2.filesystem.uuid`에 검증한 파일시스템 UUID를 지정한다. 이 값은 스토리지 풀의 UUID와 별개다. 등록 직후 새 관측값이 수집되면 해당 풀을 사용할 수 있다. 이후 호스트 재접속이나 마운트 장애가 발생하면 새 정상 관측을 받기 전까지 해당 호스트·풀 조합을 사용하지 않는다.

## 인수 조건

| 시험 | 합격 기준 |
| --- | --- |
| 31번 재현과 NFS 복구 | 격리된 NFS export에서 `netfs active + 실제 마운트 없음`을 재현한다. 서버 복구 후 ISO를 연결한 VM을 Mold에서 시작하고, 호스트 또는 Agent 재시작 없이 VM이 `Running`이 된다. 실제 NFS 원본과 ISO 연결을 확인한다. |
| NFS 장애 지속·오구성·동시 요청 | 정해진 시간 내 오류를 반환한다. 잘못된 원본 또는 비어 있지 않은 경로를 덮지 않는다. 동시 요청에서 복구 작업은 호스트·풀당 한 번만 수행되고 참조 수가 누적되지 않는다. 다른 풀과 기존 VM에 영향이 없다. |
| GFS2 호스트 하나 비정상 | 격리된 GFS2 시험 풀에서 해당 호스트만 제외한다. 자동 배치는 건강한 호스트로 진행되고, 비정상 호스트 지정은 사유와 함께 거절된다. 파일시스템 유형·UUID 불일치, 읽기 전용, 관측값 만료 조건도 확인한다. |
| GFS2 전체 비정상·순서 경합·복구 | 전체 후보가 비정상이면 새 작업이 실패한다. 배치 뒤 마운트가 사라져도 Agent가 파일 생성 또는 디스크 시작 전에 차단한다. Pacemaker 복구와 새 정상 보고 뒤 재배치가 가능하다. |
| 회귀와 롤링 배포 | 정상 GFS2 VM 시작 및 볼륨 작업, 32번 클러스터의 RBD 작업, 기존 Local 및 타 SharedMountPoint 작업이 통과한다. 관리 서버·Agent 버전이 섞인 구간과 Agent 재접속, 늦게 도착한 관측값도 확인한다. |

관련 이력은 HangCTL #2122 및 배치 기준 #2164를 참고한다.
