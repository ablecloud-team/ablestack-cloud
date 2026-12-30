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

# 할당 정책을 유지하는 볼륨 확장

오퍼링의 사용자 정의 여부는 크기 입력 방식이다. 명시적 정책은 생성 시 지정한 이미지 형식과 할당 방식이다. 오퍼링 생성 시 allocationformat과 allocationpolicy를 함께 사용하고 provisioningtype은 생략한다. 기존 Legacy 디스크는 별도 경로를 유지한다.

| 기본 저장소 | 실행 중 ROOT 및 DATA | 정지 VM 또는 미연결 DATA |
|---|---|---|
| Glue RBD | RAW off, full | RAW off, full |
| GFS2 | RAW off, falloc, full 및 QCOW2 metadata, falloc, full | 동일 |
| Local | RAW off, QCOW2 metadata | 동일 |

명시적 정책의 KVM 볼륨은 ROOT와 DATA에 같은 조합을 적용한다. 기존 오퍼링이 고정한 용량, 암호화, 공유 참조, 스냅샷, 보호 및 복구 상태, 실제 호스트의 기능 판정이 우선한다. 오퍼링 전환으로 용량을 늘릴 때도 같은 규칙을 적용한다. Legacy의 기존 처리 경로는 유지한다.

- RBD는 실행 VM의 단일 커널 매핑과 이미지 ID를 확인한다. full은 현재 게스트 용량을 유지한 채 기존 매핑의 새 영역만 초기화한다. 할당 범위를 확인한 뒤 게스트에 새 크기를 알린다. 이 과정에서 별도 클라이언트가 배타 잠금을 가져가지 않는다.
- 파일 디스크는 실행 중인 QEMU의 실제 장치와 파일 경로, 형식, inode, 크기 및 블록 작업을 확인한다. GFS2는 libvirt 11.10.0, QEMU 11.1.4 이상과 다른 연결 호스트의 비사용 확인이 필요하다. 활성 QCOW2 파일에 외부 쓰기 도구를 실행하지 않는다.
- full은 QEMU가 새 영역에 데이터를 쓸 수 있도록 파일 노드의 직접 I/O를 일시 해제할 수 있다. 쓰기를 비우고 원래 캐시 설정을 복구한 뒤 검증한다. 호스트 장애나 통신 단절 시 파일 노드의 캐시 설정도 함께 확인한다. 전체 할당은 증가량에 비례해 시간이 걸리며 게스트 I/O 지연이 발생할 수 있다.

Local은 Zone의 로컬 스토리지 설정, 소유 호스트와 풀 연결, 파일시스템을 확인한다. 공용 풀의 다른 호스트로 대신 보내지 않는다. 지원표와 함께 실제 볼륨의 [기능 조회](resize-api.ko.md)를 확인한다. 에이전트 버전, 보호, 스냅샷, 엄격한 크기 제한에 따라 추가로 차단될 수 있다.

## 작업 순서

1. 복구 가능한 백업과 점검 시간을 확보한다. 볼륨 UUID, VM, 풀, 기존 용량과 오퍼링, 할당 증거, 계정 사용량, 게스트 장치 일련번호와 데이터 해시를 기록한다.
2. 목표는 증가분이 아닌 최종 GiB다. 계정 한도는 증가량으로 확인하고 full과 falloc은 증가량의 물리 공간을 미리 확보한다. QCOW2 메타데이터와 Ceph 복제, 동시 작업 및 임계값도 고려한다. off는 쓰기에 따라 실제 사용량이 늘어난다.
3. 볼륨 상세 또는 VM 디스크에서 확장이나 오퍼링 변경을 연다. 현재 풀과 태그, 형식, 할당 정책, 로컬 여부, 암호화가 호환되는 후보를 고른다. 축소·자동 이동은 허용하지 않는다. 같은 크기의 변경은 이미지 확장을 생략한다. 정지 시 QoS는 다음 연결, 버스트 변경은 재기동 후 확인한다.
4. 비동기 작업 ID로 결과를 확인한다. API 및 DB 크기, volume.lastresize, 계정 사용량과 호스트의 rbd info 또는 정지 이미지의 qemu-img info, 실행 도메인의 virsh domblkinfo를 비교한다. 실행 이미지에 직접 쓰지 않는다.
5. Linux는 lsblk로 일련번호와 크기를 확인한다. 필요하면 SCSI 장치를 재검색하거나 점검 시간에 재기동한다. 파티션과 LVM 구조를 확인한 후 해당 계층만 growpart, pvresize, lvextend 순으로 확장한다. XFS는 마운트 지점에 xfs_growfs, ext4는 장치에 resize2fs를 사용한다. Windows는 디스크 재검색 후 인접한 미할당 영역으로 볼륨을 확장한다. 기존 데이터 해시와 파일시스템 여유 공간을 다시 확인한다.

## 중단과 복구

- 측정값 누락 시 호스트 및 풀의 Up 상태와 최신 용량 표본을 확인한다. 재기동 직후에는 첫 수집을 기다린다. 표본 누락을 여유 공간으로 간주하지 않는다.
- 응답이 끊기면 작업 ID, volume_resize_operation의 operation_id, active_volume_id, phase, observed_bytes와 evidence_json을 읽는다. 이전 이미지 ID, 풀, VM 연결과 실제 크기가 일치하는지 확인한다.
- 물리 쓰기 여부가 불명확하거나 부분 할당, 경로 불일치, 활성 블록 작업이 있으면 재요청을 중단한다. 잠금이나 저널을 직접 지우거나 축소·강제 재할당하지 않는다. 관련 로그와 게스트 쓰기 증거를 보존한다.
- ACCOUNTED는 크기와 사용량이 반영된 단계다. 동일 이미지와 목표, 기존·대상 오퍼링 및 IOPS가 일치할 때만 같은 요청으로 남은 단계를 완료한다. COMPLETED와 활성 잠금 해제, 사용량 단일 반영을 확인한다. [보호 및 중단 시험](protection.ko.md)을 참고한다.
