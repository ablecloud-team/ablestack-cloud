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

# 볼륨 확장 지원 여부 조회

getVolumeResizeCapabilities에 volumeid를 전달합니다. 프로젝트에서는 projectid를 함께 보내고, 목표 크기를 확인할 때는 size에 확장 후 전체 GiB를 지정합니다. 생략하면 현재 크기에서 1 GiB 늘릴 수 있는지 확인합니다. 조회는 작업과 용량을 예약하지 않습니다. 실행 직전에 다시 조회하며 실제 요청은 서버가 재검사합니다.

getvolumeresizecapabilitiesresponse.volumeresizecapability 응답의 주요 필드를 아래와 같이 해석합니다. 예시는 실제 환경의 실행 기록과 구분합니다.

|상황|canresize|reason|후속 조치|
|---|---|---|---|
|현재 가능|true|생략|현재 바이트와 형식, 정책 확인|
|정지 필요|false|OFFLINE_RESIZE_REQUIRED|VM 정지 후 재조회|
|미지원|false|ALLOCATION_OPERATION_UNSUPPORTED|현재 형식과 정책 유지|
|Agent 미응답|false|RESIZE_AGENT_UNAVAILABLE|호스트 연결 확인|
|계약 불일치|false|RESIZE_CAPABILITY_STALE|Agent 버전 확인|
|상태 불명|false|ALLOCATION_RESIZE_STATE_UNKNOWN|볼륨과 연결 상태 재조회|
|보호 또는 사용 중|false|VOLUME_PROTECTED_OR_BUSY|진행 중인 작업과 보호 상태 확인|
|공간 부족|false|INSUFFICIENT_CAPACITY|풀 여유 용량 확인|

canchangeoffering이 true여도 compatibleofferings가 0이면 offeringreason이 NO_COMPATIBLE_OFFERING입니다. listDiskOfferings에 같은 volumeid와 프로젝트 범위를 전달하고 각 페이지의 resizecompatible과 resizereason을 확인합니다. 기존 정책 필드가 없는 볼륨은 기존 API 흐름을 따릅니다.

lastresize는 마지막으로 검증한 증거의 JSON 문자열입니다. recovery가 있으면 같은 이미지에 확장 명령을 다시 보내지 않습니다. ACCOUNTED는 크기 정산이 끝난 상태이며 기존 변경 요청의 오퍼링과 QoS만 재시도합니다.
