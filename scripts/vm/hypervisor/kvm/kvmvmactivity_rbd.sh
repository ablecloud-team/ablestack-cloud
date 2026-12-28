#!/bin/bash
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.
help() {
   printf "Usage: $0
                    -p rbd pool name
                    -n pool auth username
                    -s pool auth secret
                    -h host
                    -i source host ip
                    -u volume uuid list
                    -t time on ms\n"
   exit 1
}
#set -x
PoolName=
PoolAuthUserName=
PoolAuthSecret=
HostIP=
SourceHostIP=
UUIDList=
interval=0
skeyPath="/var/lib/libvirt/images/"

while getopts 'p:n:s:h:i:u:t:' OPTION; do
   case $OPTION in
   p)
      PoolName="$OPTARG"
      ;;
   n)
      PoolAuthUserName="$OPTARG"
      ;;
   s)
      PoolAuthSecret="$OPTARG"
      ;;
   h)
      HostIP="$OPTARG"
      ;;
   i)
      SourceHostIP="$OPTARG"
      ;;
   u)
      UUIDList="$OPTARG"
      ;;
   t)
      interval="$OPTARG"
      ;;
   *)
      help
      ;;
   esac
done

if [ -z "$PoolName" ]; then
   exit 2
fi

# 1차 확인 : heartbeat 파일 체크
Timestamp=$(date +%s)
CurrentTime=$(date +"%Y-%m-%d %H:%M:%S")
getHbTime=$(
  timeout 1.8 rbd -p "$PoolName" \
      --id "${PoolAuthUserName}" \
      -m "${SourceHostIP}" \
      -K "${skeyPath}${PoolAuthSecret}" \
      image-meta get "MOLD-HB-${HostIP}" "${HostIP}" 2>/dev/null
)
hb_rc=$?
if [ $hb_rc -eq 0 ] && [ -n "$getHbTime" ]; then
   diff=$(expr $Timestamp - $getHbTime)
   getHbTimeFmt=$(date -d @${getHbTime} '+%Y-%m-%d %H:%M:%S')
   logger -p user.info -t MOLD-HA-AC "[Checking] 호스트:$HostIP | HB 파일 체크(RBD, 스토리지:$PoolName) > [현 시간:$CurrentTime | HB 파일 시간:$getHbTimeFmt | 시간 차이:$diff초]"
   if [ $diff -le $interval ]; then
      logger -p user.info -t MOLD-HA-AC "[Result]   호스트:$HostIP | HB 체크 결과(RBD, 스토리지:$PoolName) > [HOST STATE : ALIVE]"
      echo "### [HOST STATE : ALIVE] in [PoolType : RBD] ###"
      exit 0
   fi
elif [ $hb_rc -eq 124 ]; then
   logger -p user.warn -t MOLD-HA-AC "[Checking] 호스트:$HostIP | HB 파일 체크 타임아웃(1.8초, RBD 스토리지:$PoolName) -> Libvirt 포트 상태로 재확인"
fi

# 2차 확인 : Libvirt 포트 및 RBD 이미지 사용 여부 체크
# 소프트 셧다운 시 Ping(NIC)이 꺼지기까지 수십 초가 걸리지만, Libvirt 서비스는 즉시 종료됩니다.
# 루프 진입 전 호스트의 Libvirt 포트(16509/16514)를 1회만 빠르게 확인하여 볼륨별 반복 대기 및 타임아웃을 방지합니다.
if ! (timeout 0.3 bash -c "</dev/tcp/$HostIP/16509" >/dev/null 2>&1 || timeout 0.3 bash -c "</dev/tcp/$HostIP/16514" >/dev/null 2>&1); then
   logger -p user.warn -t MOLD-HA-AC "[Checking] 호스트:${HostIP} | Libvirt 포트(16509/16514) 닫힘 -> 소프트 셧다운 또는 호스트 다운으로 간주"
   logger -p user.info -t MOLD-HA-AC "[Result]   호스트:$HostIP | HB 체크 결과(RBD, 스토리지:$PoolName) > [HOST STATE : DEAD] Libvirt 포트 응답 없음 => 호스트가 다운된 것으로 간주됨"
   echo "### [HOST STATE : DEAD] Libvirt port unreachable => Considered host down in [PoolType : RBD] ###"
   exit 0
fi

if [ -z "$UUIDList" ]; then
   if [ $hb_rc -eq 124 ]; then
      logger -p user.warn -t MOLD-HA-AC "[Result]   호스트:$HostIP | HB 체크 타임아웃이나 Libvirt 포트 응답 정상(볼륨 목록 비어 있음) > [HOST STATE : ALIVE]"
      echo "### [HOST STATE : ALIVE] in [PoolType : RBD] ###"
      exit 0
   fi
   logger -p user.info -t MOLD-HA-AC "[Result]   호스트:$HostIP | HB 체크 결과(RBD, 스토리지:$PoolName) > [HOST HOST STATE : DEAD] 볼륨 UUID 목록이 비어 있음 => 호스트가 다운된 것으로 간주됨"
   echo " ### [HOST STATE : DEAD] Volume UUID list is empty => Considered host down in [PoolType : RBD] ###"
   exit 0
fi

for img in $(echo "$UUIDList" | tr ',' ' '); do
   if [ -z "$img" ] || [ "$img" = "null" ]; then
      continue
   fi

   # rbd status 명령어 실행 (1초 타임아웃 적용)
   output=$(timeout 1 rbd status "${PoolName}/${img}" \
      --id "${PoolAuthUserName}" \
      -m "${SourceHostIP}" \
      -K "${skeyPath}${PoolAuthSecret}" 2>&1)
   res=$?

   if [ $res -eq 124 ]; then
      logger -p user.warn -t MOLD-HA-AC "[Result]   호스트:${HostIP} | rbd status 타임아웃(${img})이나 Libvirt 포트 응답 정상 > [HOST STATE : ALIVE]"
      echo "### [HOST STATE : ALIVE] in [PoolType : RBD] ###"
      exit 0
   fi

   # rbd status 명령어 자체가 실패했거나 (exit code != 0) Watchers: none 인 경우 패스
   if [ $res -ne 0 ]; then
      logger -p user.warn -t MOLD-HA-AC "[Checking] 호스트:${HostIP} | rbd status 명령어 실패 (${img}) : $output"
      continue
   fi

   if echo "$output" | grep -q '^ *Watchers: none'; then
      continue
   fi

   # rbd status 성공 + Watcher 존재 + Libvirt 포트 정상 => ALIVE
   logger -p user.info -t MOLD-HA-AC "[Result]   호스트:${HostIP} | AC 체크 결과(RBD, 스토리지:$PoolName) > [HOST STATE : ALIVE] ${img} 볼륨에 Watcher 모니터 존재 및 네트워크 응답 확인"
   echo "### [HOST STATE : ALIVE] in [PoolType : RBD] ###"
   exit 0
done
# 끝까지 빠져나왔으면 DEAD
logger -p user.info -t MOLD-HA-AC "[Result]   호스트:${HostIP} | HB 체크 결과(RBD, 스토리지:$PoolName) > [HOST STATE : DEAD] 볼륨 이미지 목록의 정상 동작을 확인할 수 없음 => 호스트가 다운된 것으로 간주됨"
echo "### [HOST STATE : DEAD] Unable to confirm normal activity of volume image list => Considered host down in [PoolType : RBD] ###"
exit 0
