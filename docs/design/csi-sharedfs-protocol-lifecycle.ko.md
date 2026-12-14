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

# ABLESTACK CSI의 SharedFS 프로토콜 선택형 프로비저닝 설계

[Epic #2197](https://github.com/ablecloud-team/ablestack-cloud/issues/2197) · [설계 및 구현 이슈 #2212](https://github.com/ablecloud-team/ablestack-cloud/issues/2212)

## 목표와 사용자 계약

운영자는 StorageClass에서 NFS, SMB/CIFS, iSCSI 또는 NVMe-oF를 선택한다. 애플리케이션 사용자는 그 StorageClass를 지정한 PVC를 만든다. ABLESTACK CSI의 기존 provisioner인 `csi.cloudstack.apache.org`가 Mold SharedFS 인스턴스와 PVC 전용 DATA 볼륨을 생성하고, 선택한 프로토콜의 접근점과 권한을 구성한다. Kubelet은 같은 CSI 드라이버를 호출해 Pod에 볼륨을 연결한다. 최초 수용 시험은 PVC에 대응하는 SharedFS와 접근점이 비어 있는 상태에서 시작한다.

운영자는 CKS 클러스터의 네트워크와 디스크 오퍼링을 StorageClass에 지정한다. 새 SharedFS를 만들 때는 SharedFS 컴퓨트 오퍼링도 지정한다. CSI는 클러스터 UUID와 PVC UID로 생성 요청을 식별하고, Mold의 기존 SharedFS 구성 API로 접근점을 관리한다.

| 사용 방법 | CSI가 수행하는 작업 |
|---|---|
| 새 SharedFS 생성 | PVC에서 선택한 프로토콜로 SharedFS와 DATA를 만들고 Pod에 연결한다. |
| 기존 SharedFS에 공유 추가 | StorageClass에 `csi.cloudstack.apache.org/existing-sharedfs-id`를 지정한다. 기존 SharedFS에서 새 PVC 전용 DATA와 공유를 만들고, 기존 NFS PVC와 DATA를 계속 사용한다. |
| 기존 PV의 프로토콜 활성화 | 이미 SharedFS에 연결된 DATA를 정적 CSI PV의 `sharedfs-existing:<SharedFS UUID>:<DATA UUID>:<protocol>` 핸들로 참조한다. `Retain`을 사용하고 파일시스템은 기존 형식과 권한으로 마운트한다. |

다른 CKS 워크로드에서 만든 SharedFS나 운영자가 준비한 SharedFS를 재사용하려면 Mold의 `kubernetes.csi.sharedfs.approved.sources` 설정에 `CKS UUID/SharedFS UUID`를 등록한다. 정적 PV는 `CKS UUID/SharedFS UUID/DATA UUID` 승인이나 해당 클러스터 소유 DATA가 필요하다. 데이터 일관성을 위해 파일 공유에서 사용 중인 DATA를 쓰기 가능한 블록 대상으로 다시 연결할 수 없다.

GFS2와 RBD는 물리 스토리지 풀 선택이며 NFS, SMB, iSCSI와 NVMe-oF는 그 DATA를 Kubernetes 노드에 전달하는 프로토콜이다. SharedFS의 DATA 풀은 Mold가 해당 프로토콜과 오퍼링 조합을 검증한 뒤 배치한다. 기존 GFS2·RBD StorageClass의 VM 디스크 attach 계약과 기존 PV 핸들은 그대로 유효하다.

## StorageClass와 지원 모드

| StorageClass 예시 | `protocol` | PVC 모드 | Mold가 만들 접근점 | CSI 노드 연결 |
|---|---|---|---|---|
| `mold-sharedfs-nfs` | `nfs` | `Filesystem` / `ReadWriteMany` | NFSv4.1 export와 허용 노드 IP ACL | `mount.nfs`, POSIX UID/GID, root squash |
| `mold-sharedfs-smb` | `smb` | `Filesystem` / `ReadWriteMany` | SMB3 share, 전용 서비스 계정과 share ACL | `mount.cifs`와 PVC 전용 인증 정보 |
| `mold-sharedfs-iscsi` | `iscsi` | `Block` 또는 `Filesystem` / `ReadWriteOnce` | 대상 IQN, LUN, initiator IQN ACL과 CHAP | `iscsiadm` 로그인, 지정 LUN 식별 |
| `mold-sharedfs-nvmeof` | `nvmeof` | `Block` 또는 `Filesystem` / `ReadWriteOnce` | NVMe/TCP subsystem, namespace와 Host NQN ACL | `nvme-cli` 연결, 지정 namespace 식별 |

첫 검증 범위는 192의 Linux amd64/KVM 노드다. 파일 모드는 서버가 관리하는 파일시스템을 마운트한다. 블록의 `Filesystem` 모드는 노드에서 확인된 빈 장치를 한 번 포맷하고, `Block` 모드는 장치를 Pod의 `volumeDevices`에 전달한다. 블록 다중 쓰기의 지원 조건은 클러스터 파일시스템, 예약 및 장애 시 펜싱 검증이다.

아래는 새 SharedFS에서 NVMe-oF를 사용하는 StorageClass와 PVC 예시다. PVC를 만들 때 해당 프로토콜의 StorageClass 이름을 지정한다. `WaitForFirstConsumer`에서 선택된 노드의 토폴로지와 정책 zone이 일치해야 한다.

```yaml
apiVersion: storage.k8s.io/v1
kind: StorageClass
metadata:
  name: mold-sharedfs-nvmeof
provisioner: csi.cloudstack.apache.org
parameters:
  csi.cloudstack.apache.org/backend: sharedfs
  csi.cloudstack.apache.org/protocol: nvmeof
  csi.cloudstack.apache.org/network-id: "<CKS 네트워크 UUID>"
  csi.cloudstack.apache.org/service-offering-id: "<SharedFS 컴퓨트 오퍼링 UUID>"
  csi.cloudstack.apache.org/disk-offering-id: "<DATA 디스크 오퍼링 UUID>"
reclaimPolicy: Delete
volumeBindingMode: WaitForFirstConsumer
allowVolumeExpansion: false
---
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: app-data
spec:
  storageClassName: mold-sharedfs-nvmeof
  accessModes: [ReadWriteOnce]
  volumeMode: Block
  resources:
    requests:
      storage: 20Gi
```

## 생성부터 마운트까지

```mermaid
flowchart LR
    A["PVC와 StorageClass"] --> B["ABLESTACK CSI Controller"]
    B --> C["Mold의 PVC 소유권 등록"]
    C --> D["SharedFS 생성 또는 기존 SharedFS 사용"]
    D --> E["전용 DATA 생성 또는 기존 PV의 DATA 확인"]
    E --> F["ControllerPublishVolume에서 접근점 구성과 노드 권한 적용"]
    F --> G["NodeStageVolume에서 마운트 또는 블록 연결"]
    G --> H["NodePublishVolume에서 Pod에 전달"]
```

| CSI 호출 | 처리와 완료 조건 |
|---|---|
| `CreateVolume` | 요청 용량, 프로토콜, PVC 식별자, 정책과 zone을 검증한다. 선택한 방식으로 SharedFS와 DATA를 확인한 뒤 PVC 핸들, 실제 용량과 토폴로지를 반환한다. 접근점은 ControllerPublishVolume에서 구성한다. |
| `ControllerPublishVolume` | `nodeId`가 같은 클러스터의 승인된 노드인지 확인하고 노드 IP, initiator IQN 또는 host NQN에 맞는 접근권을 적용한다. 파일 볼륨은 요청한 워커별 권한이 데이터 경로에 적용된 뒤 연결 정보를 반환하고, 블록 볼륨은 이전 노드의 쓰기 권한과 세션이 해제되거나 펜싱된 뒤 새 노드를 승인한다. |
| `NodeStageVolume` / `NodePublishVolume` | 노드의 스토리지 네트워크에서 파일 마운트 또는 블록 연결을 수행한다. 블록은 예상 장치 ID와 용량을 검증하고, 파일은 마운트 원본을 확인한다. 같은 노드의 여러 Pod는 공통 staging을 재사용한다. |
| `NodeUnpublishVolume` / `NodeUnstageVolume` / `ControllerUnpublishVolume` | 마지막 참조가 해제되면 마운트나 세션을 정리한다. 이어서 해당 노드에 대한 접근권을 회수한다. 서버와 노드가 관측한 연결 상태가 불명확하면 이를 기록하고 안전한 재연결 조건을 확인한다. |
| `DeleteVolume` | Kubernetes의 `Delete` 정책에 따라 PVC가 소유한 Share/Export 또는 LUN/Namespace, ACL, 인증 정보, DATA 볼륨과 SharedFS를 회수한다. `Retain`이면 원본과 소유권 기록을 보존한다. |

### Mold에 재사용할 구성 단계

CSI는 기존 Mold SharedFS와 Storage Service API를 사용한다. Mold는 CKS 클러스터의 전용 API 키와 리소스 식별자를 함께 확인한다. SharedFS 및 DATA의 소유 클러스터, 네트워크, 노드, 프로토콜 접근권을 API 요청마다 검증한다.

공통 흐름은 `createSharedFileSystem`과 `enableStorageServiceProtocol`에 대응한다. 서버에서 프로토콜별 사전검사와 실제 구성 관측을 자동으로 수행한다.

| 프로토콜 | 기존 Mold 구성 서비스에 대응하는 단계 |
|---|---|
| NFS | `createStorageNfsExport`로 전용 DATA에 export를 만든다. `createStorageNfsAcl`로 허용 노드를 반영한다. |
| SMB | `createStorageSmbShare`에서 DATA별 share와 로컬 서비스 계정을 구성한다. 초기 인증 프로파일은 SMB3의 인증된 로컬 계정이다. |
| iSCSI | `createStorageIscsiTarget`에 전용 DATA와 LUN을 지정한다. `createStorageIscsiAcl`에 노드 IQN과 CHAP을 적용한다. |
| NVMe-oF | `prepareStorageServiceNvmeOfVm`으로 `KERNEL_NVMET`을 확인한다. `allowAnyHost=false`로 서브시스템을 만들고, namespace와 CKS 노드의 Host NQN ACL을 구성한다. DH-HMAC-CHAP 없이 NVMe/TCP로 연결하며 스토리지 네트워크 격리와 Host NQN 허용 목록으로 접근 범위를 제한한다. |

## 소유권, 재시도와 안전한 회수

- CSI는 외부 프로비저너가 전달하는 `pvc-<UID>`를 검증한다. 새 SharedFS의 생성 요청 키와 이름은 클러스터와 PVC의 UUID에서 계산한다. 재사용 시에는 해당 클러스터의 PVC별 DATA 이름을 조회해 기존 요청을 이어간다. 같은 이름으로 사양이 다르거나 DATA가 여러 개 발견되면 충돌을 반환한다.
- 프로토콜 변경은 Mold의 구성 사전검사, revision 및 요청 ID를 사용한다. 반복 호출은 이미 적용된 구성과 ACL을 조회한다. 블록 대상의 새 쓰기 노드는 Mold 구성 잠금 안에서 검사한다.
- SMB 암호와 iSCSI CHAP 비밀은 드라이버에 필요한 Kubernetes Secret으로 전달한다. 정적 PV에서 Secret이 필요한 프로토콜은 관리자가 ControllerPublish 및 NodeStage Secret 참조를 선언한다.
- 기존 SharedFS를 재사용한 PVC를 삭제할 때 해당 PVC의 접근점과 DATA만 회수한다. 새 SharedFS를 만든 PVC의 삭제는 공유 중인 DATA가 있는 동안 서버 삭제를 보류한다. 정적 PV에서는 데이터와 기존 접근점을 보존한다.

## 폐쇄망 배포와 수용 시험

기존 CSI 선택형 ISO에 동일 드라이버의 controller·node 이미지와 digest를 고정한다. 노드 구성에는 `mount.nfs`, `mount.cifs`, iSCSI initiator, `nvme-cli` 및 대응 커널 기능을 포함한다. 노드 스토리지 세션은 호스트 스토리지 네트워크에서 연다. Mold가 SharedFS VM을 배치할 때는 선택한 프로토콜에 필요한, 사전 검증된 서명 런타임을 사용한다. CKS 생성 시 해당 이미지와 호스트 의존성을 미리 반입하고, StorageClass가 참조한 프로파일의 기능을 할당 전에 점검한다.

| 검증 축 | 192 수용 기준 |
|---|---|
| 자동 생성·연결 | 프로토콜별 초기 상태에서 PVC를 선언한다. SharedFS VM·DATA·접근점·ACL이 자동으로 생기고, 결과 PV의 드라이버가 `csi.cloudstack.apache.org`이며 Pod가 해당 데이터를 사용할 수 있는지 확인한다. |
| 파일 RWX | NFS와 SMB 각각에서 두 워커가 동시 마운트하고 교차 읽기·쓰기와 체크섬을 검증한다. 미승인 노드·인증 주체의 접근을 거부한다. |
| 블록 RWO | iSCSI와 NVMe/TCP 각각에서 raw Block과 Filesystem을 검증한다. IQN/LUN 또는 NQN/NSID와 실제 장치가 일치하고, NVMe-oF는 CHAP 없이 허용된 Host NQN에서 연결하며, 다른 노드로 이동할 때 이전 쓰기 세션이 해제됐는지 확인한다. |
| 기존 SharedFS와 PV | NFS PVC가 연결된 SharedFS에 SMB 또는 블록 PVC를 추가한다. SharedFS UUID 일치와 DATA UUID 분리를 확인한다. 기존 PV의 프로토콜만 활성화하고 기존 파일의 체크섬과 권한을 검증한다. |
| 장애·복구 | 단계별 응답 유실, 컨트롤러 재시작, 인증 실패 및 중복 PVC 요청을 주입한다. 같은 소유권 아래 구성 자원이 하나씩 유지되고 사용자 자원에 영향이 없는지 대조한다. |
| 회수·회귀 | 네 프로토콜의 Retain·Delete, 기존 GFS2·RBD RWO, CSI 자동 설치, 외부 차단과 패키지 오프라인 사용을 검증한다. |

스냅샷·복제·확장 지원은 프로토콜별 데이터 일관성과 장애 복구 시험을 거쳐 StorageClass에 반영한다.

[Mold 프로토콜과 권한 모델](../../api/src/main/java/org/apache/cloudstack/storage/dataservice/StorageServiceInstance.java) · [CSI v1.9 RPC 계약](https://github.com/container-storage-interface/spec/blob/v1.9.0/spec.md) · [Kubernetes PV 접근 모드](https://kubernetes.io/docs/concepts/storage/persistent-volumes/#access-modes)
