# SharedFS와 CSI 통합 검증 기록

[Epic #2428](https://github.com/ablecloud-team/ablestack-cloud/issues/2428) · [Mold PR #2445](https://github.com/ablecloud-team/ablestack-cloud/pull/2445) · [CSI PR #4](https://github.com/ablecloud-team/ablestack-kubernetes-csi/pull/4)

## 판정 범위

12월 31일에 진행한 중간 실증이다. 두 환경은 실사용량 기반 배치를 유지했다. Mold 화면에서 자원과 작업 내역을 확인하고 Headlamp에서 시험 Pod와 PVC를 조작했다. 각 행은 수행 당시의 결과이며 최종 단일 버전의 회귀 시험은 남아 있다.

| 시나리오 | 31번 | 22번 |
|---|---|---|
| 수동 4종 구성 | 구성 확인, NFS 읽기·쓰기 확인 | 구성 확인, NFS 읽기·쓰기 확인 |
| 기존 소스의 CSI 4종 | 원본 마커 기록 및 읽기 확인 | 원본 마커 기록 및 읽기 확인 |
| 최초 신규 PVC 4종 동시 요청 | 4개 모두 첫 읽기·쓰기 확인 | iSCSI와 NVMe-oF 확인. NFS VM 기동 실패, SMB 공유 준비 실패 |
| 일반 중지 후 시작 | NFS·NVMe-oF 및 재시도형 SMB 복구 | NFS·NVMe-oF 및 재시도형 SMB 복구 |
| 쓰기 중 중단된 iSCSI | 읽기 전용 전환 후 3개를 동일 PVC로 재연결 | 읽기 전용 전환 후 2개를 동일 PVC로 재연결 |
| 별도 재시작 | 수동·CSI NFS 및 SMB, NVMe-oF, iSCSI 3개 복구 | 수동·CSI NFS, SMB, NVMe-oF 및 iSCSI 2개 복구 |

### 확인 방법과 시간

- 09시 08분경 일반 중지 후 약 21초 뒤 시작을 요청했다. iSCSI 재연결은 Headlamp에서 mix-iscsi-c 및 peerone-c, 31번 peertwo-c의 READOK 직후 WRITEOK를 확인했다. 마지막 22번 확인은 09시 32분 59초였다. 이 시간에는 노드 및 컨트롤러 교체와 개별 조치가 포함돼 있다.
- 09시 24분경 신규 4종을 요청했다. 31번은 09시 33분 15초까지 마지막 iSCSI 쓰기를 확인했다. 22번에서 발생한 [생성 오류](https://github.com/ablecloud-team/ablestack-cloud/issues/2443)와 [SMB 경로 준비 실패](https://github.com/ablecloud-team/ablestack-cloud/issues/2433)를 추적 중이다.
- 09시 35분경 별도 재시작을 요청했다. 동일 PVC를 사용하는 mix-smb-c가 기존 파일 대조와 새 쓰기를 마친 시각은 31번 09시 43분 18초, 22번 09시 46분 01초다. 22번 mix-nvmeof-b는 09시 40분 23초, peerone-d는 09시 49분 25초에 같은 증거를 확인했다. 시각은 한국 시간이다.
- Mold 21a65c81e6c 및 UI 5fae1f5b37d, CSI 컨트롤러 c256ee0 및 노드 4b9daa8로 진행 중이다. 초기의 시험 버전 기록은 두 PR에 있다. 09시 57분경 31번 iSCSI ACL 삭제 및 22번 SMB 생성의 미실행 작업을 각 환경의 작업 내역에서 확인하고 정리했다. 이후 CSI 컨트롤러를 095fb6a로 교체했다. 22번 신규 SMB는 재점검 후에도 거절됐고 기존 소스의 4종은 양쪽 모두 원본을 다시 확인했다.
- 31번은 NVMe-oF 10시 02분 08초, iSCSI peertwo-d 10시 02분 33초, mix-iscsi-d 10시 04분 04초, peerone-d 10시 07분 48초에 원본 읽기와 쓰기를 확인했다. 22번 mix-iscsi-d는 10시 07분 49초에 확인했다. 진단과 운영자 조치를 포함해 약 32분이 걸렸다. [작업별 기록](https://github.com/ablecloud-team/ablestack-cloud/issues/2434#issuecomment-8240185122)을 참고한다.

## 운영자가 계획 중단 전에 확인할 항목

1. 쓰기를 중지하고 애플리케이션의 버퍼를 비운다. 블록 볼륨은 워크로드를 정상 종료하고 이전 연결 해제를 기다린다. Headlamp 이벤트에 이전 연결 삭제 진행 메시지가 남으면 재시작을 미룬다.
2. Mold의 작업 내역과 프로토콜별 세션을 함께 확인한다. 세션 0개만으로 권한 회수 완료를 판정할 수 없다. 조회 실패, 복구 대기 또는 진행 중인 작업이 있으면 먼저 결과를 확인한다.
3. 재기동 후 부팅 복구 화면과 실제 허용된 클라이언트를 비교한다. 로컬 주소가 ACL에 없을 때는 허용된 클라이언트의 읽기·쓰기로 확인한다.
4. SMB에서 오류 즉시 종료형 프로그램은 워크로드 재시작이 필요할 수 있다. 블록 파일시스템이 읽기 전용으로 바뀌면 쓰기를 중단하고 같은 PVC와 장치 식별자를 확인한다. 강제 분리나 초기화는 하지 않는다.
5. 기존 파일을 덮어쓰기 전에 원본을 대조하고 별도 시험 파일 쓰기, 동기화 및 재읽기를 확인한다. 연결 수, Bound 또는 Running 표시는 이 검증을 대신할 수 없다.

## 출시 전 남은 항목

수동 SMB·블록 클라이언트, 독립된 신규 세트 반복, 실패가 발생한 원래 PVC의 처리 결과, 인증·권한 회수 실패, 선택 삭제 및 수동 데이터 보존, 임시 승인과 시험 자원 정리를 검증한다. 두 환경 모두 같은 최종 후보에서 다시 확인할 때까지 출시 판정을 보류한다.
