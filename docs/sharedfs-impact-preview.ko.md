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
# SharedFS 중단 영향과 연결 상태 목업

아래 값은 화면 검토용 예시입니다. 시험 결과는 이슈에 기록합니다.

## 공유 파일 시스템 중지

> ⚠️ **변경 전에 쓰기를 멈추고 데이터를 동기화하세요.**
>
> 서버가 시작되면 워크로드 로그와 기존 파일을 확인한 뒤 쓰기를 재개하세요.

**storage-demo**　 ↻ 업데이트<br>
연결 조회 시각　2026. 12. 31. 오전 9:00:00

| 서비스 | 관측 연결 및 영향 | DATA |
|---|---|---|
| NFS | 2개 · 응답이 지연될 수 있습니다. | files-01 |
| SMB | 1개 · 읽기·쓰기가 실패할 수 있습니다. 종료된 Pod는 같은 PVC로 다시 시작하세요. | share-02 |
| iSCSI | 3개 · 기존 세션과 장치를 확인한 뒤 다시 연결하세요. | db-01, db-02, db-03 |
| NVMe-oF | 확인 불가 · 컨트롤러와 네임스페이스를 확인한 뒤 다시 연결하세요. | cache-01 |

이 공유 파일 시스템을 중지할 것인지 확인해 주십시오.

○ 강제　　　　　　　　　　　　　　　　　　　[ 취소 ]　[ 확인 ]

재시작 대화상자는 같은 표와 안내를 표시하며 기존 정리 옵션을 유지합니다. 좁은 화면에서는 DATA를 서비스 안내 아래에 표시합니다. 확인할 수 없는 세션 수는 0으로 표시하지 않습니다.

## 관리 범위와 복구 확인

**storage-demo**　혼합　·　서버 사용 가능　·　클라이언트 I/O 미확인

| 서비스 | 관리 범위 | PVC | DATA | 현재 연결 | 작업 |
|---|---|---|---|---|---|
| NFS | 수동 | — | files-01 | 1개 | 상세 |
| SMB | CSI | claim-02 | share-02 | 다시 조회 필요 | 업데이트 |
| iSCSI | CSI | claim-03 | db-01 | 1개 | 상세 |
| NVMe-oF | 확인 불가 | — | cache-01 | 확인 불가 | 업데이트 |

> CSI에서 관리하는 볼륨은 소비자와 회수 정책을 확인하고 Kubernetes에서 해제하세요. 직접 삭제하면 해당 PVC의 데이터가 손실될 수 있습니다.

초기 구성 시각과 서버의 현재 상태를 분리하고 사용자 파일의 읽기·쓰기는 클라이언트에서 확인합니다.
