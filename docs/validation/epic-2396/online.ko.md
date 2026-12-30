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

# 실행 중 ROOT 및 DATA 확장 검증

31 Mold에서 전용 컴퓨트 오퍼링과 디스크 오퍼링을 연결해 조합별로 Rocky Linux VM을 배포했다. 새 ROOT와 DATA는 각 VM에 같은 형식과 정책을 사용했다. 게스트의 /var/tmp는 ROOT의 /dev/sda4 XFS이며, 확장 전 1 MiB 난수 파일을 만들고 SHA-256과 부팅 ID를 저장했다. 4 KiB를 쓰고 fsync한 뒤 원본과 비교하는 과정을 반복하면서 sda의 섹터 수를 기록했다. 장치의 새 용량 인식과 게스트 파티션·파일시스템 확장은 구분한다.

## 시험 중 발견한 문제

- 활성 QCOW2를 다른 호스트에서 qemu-img로 조회하면 공유 쓰기 잠금이 거부됐다. UI 작업 bb3c629a는 변경 전에 중단됐다. 수정 후 소유 호스트의 QEMU에서만 가상 크기와 형식을 읽고 다른 호스트는 파일시스템 UUID, inode와 열린 파일을 점검한다.
- QEMU의 직접 I/O에서 full 사전 할당이 정렬 오류로 거부됐다. 파일 노드를 일시적으로 버퍼링하고 작업 후 flush와 캐시 복구를 검증한다. 원래 지정되지 않은 aio를 임의로 지정하지 않는다.
- RBD/full 초기 시험에서 별도 librbd 클라이언트의 명시적 배타 잠금으로 KRBD 쓰기가 거부됐다. 전용 게스트의 init이 종료돼 재부팅된 이 시도는 실패다. 해당 구현은 배포하지 않았다. 게스트와 커널 로그, 원본 및 신규 데이터 해시를 확인하고 시험 이미지를 정리했다.
- 31·32의 수정 후 격리 테스트는 단일 KRBD 매핑으로 64→128 MiB를 전부 할당했다. VM이 각각 49회와 60회 쓰는 동안 용량을 인식했고 처음 1 MiB와 신규 120 MiB 위치의 해시가 일치했다. 게스트 부팅은 한 번이고 I/O 오류가 없었다.
- GFS2 6가지와 Local 2가지의 격리 시험도 64→128 MiB 확장, 기존 패턴과 신규 기록 검증을 통과했다. QCOW2는 종료 후 qemu-img check를 수행했다.

## 실환경 결과

초기 VM·오퍼링·미연결 DATA 준비에는 API를 사용했다. UI 전용 지시 이후 10대 모두 Mold 한국어 UI에서 DATA를 연결하고 ROOT와 DATA를 각각 확장했다. 아래 작업 ID는 UI가 제출한 비동기 작업 UUID 앞 8자리다. DATA는 모두 1→2 GiB로 확장했다. 마지막 열은 ROOT 용량 변경이 관측된 쓰기 반복 회차다.

| VM | 저장소 | 형식/할당 | ROOT GiB | ROOT 작업 | DATA 작업 | 회차 |
| --- | --- | --- | --- | --- | --- | ---: |
| 789 | RBD | RAW/off | 11→12 | 78492b3b | bfdd51d1 | 338 |
| 790 | GFS2 | QCOW2/falloc | 10→11 | 8ff2d97f | 355b0755 | 202 |
| 791 | Local | RAW/off | 11→12 | 545dbff4 | 91280fb5 | 345 |
| 792 | RBD | RAW/full | 10→11 | f652cd14 | 6be461cb | 229 |
| 793 | GFS2 | QCOW2/full | 10→11 | f8147842 | 2919cb7b | 241 |
| 794 | Local | QCOW2/metadata | 11→12 | 080429f0 | d057a91a | 347 |
| 795 | GFS2 | RAW/off | 10→11 | ea110178 | 957ec58c | 249 |
| 796 | GFS2 | RAW/full | 10→11 | 7666b255 | cf8c9f5d | 258 |
| 797 | GFS2 | RAW/falloc | 10→11 | 86136a96 | 7d45f0cc | 270 |
| 798 | GFS2 | QCOW2/metadata | 10→11 | 4ed868bb | 5eeb4a40 | 279 |

20건 모두 UI에서 성공했다. VM 789는 추가로 UI에서 동일 정책 오퍼링으로 변경하면서 ROOT를 12→13 GiB로 확장했다(da3d89e4). 게스트 10대 모두 부팅 ID와 원본 해시가 유지됐고 쓰기 후 비교를 612회 이상 수행했다. 각 게스트의 sda와 sdb가 목표 크기를 인식했다. 게스트 파티션과 파일시스템의 크기는 변경하지 않았다.
