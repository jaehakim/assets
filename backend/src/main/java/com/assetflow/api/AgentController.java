package com.assetflow.api;

import com.assetflow.service.AgentAuth;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.*;

@RestController
@RequestMapping("/api/v1/agents")
public class AgentController {
  private final JdbcTemplate db;
  private final AgentAuth auth;
  private final NetworkDiscovery network;
  private final int softwareLimit; // CR-023
  private final boolean removalProtection; // Agent 0.3.1: 제거 보호 정책(킬 스위치 AGENT_REMOVAL_PROTECTION=false)
  public AgentController(JdbcTemplate db,AgentAuth auth,@Value("${assetflow.software-limit:2000}")int softwareLimit,
      @Value("${assetflow.agent-removal-protection:true}")boolean removalProtection){this.db=db;this.auth=auth;this.network=new NetworkDiscovery(db);this.softwareLimit=softwareLimit;this.removalProtection=removalProtection;}

  @PostMapping("/register")
  public ResponseEntity<?> register(@RequestHeader(value="X-Registration-Token",required=false)String key,@Valid @RequestBody Models.Register x,HttpServletRequest req){
    if(!auth.registrationValid(key))return ResponseEntity.status(401).body(Map.of("error","invalid registration token"));
    byte[] b=new byte[32];new SecureRandom().nextBytes(b);String token=Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    var found=db.queryForList("SELECT id,version,blocked_at FROM agent WHERE agent_key=?",x.agentKey());
    // FR-016: 차단된 PC는 등록 토큰이 있어도 재등록(새 장치 토큰 발급)할 수 없다.
    if(!found.isEmpty()&&found.getFirst().get("blocked_at")!=null)return ResponseEntity.status(403).body(Map.of("error","agent blocked"));
    UUID id=found.isEmpty()?UUID.randomUUID():(UUID)found.getFirst().get("id");
    if(found.isEmpty()){
      db.update("INSERT INTO agent(id,agent_key,hostname,version,token_hash,last_ip)VALUES(?,?,?,?,?,?)",id,x.agentKey(),x.hostname(),x.version(),AgentAuth.hash(token),req.getRemoteAddr());
      db.update("INSERT INTO agent_update_history(agent_id,to_version,event_type) VALUES(?,?,'REGISTERED')",id,x.version());
    }else{
      String previous=Objects.toString(found.getFirst().get("version"),null);
      if(!Objects.equals(previous,x.version()))db.update("INSERT INTO agent_update_history(agent_id,from_version,to_version,event_type) VALUES(?,?,?,'VERSION_CHANGED')",id,previous,x.version());
      db.update("UPDATE agent SET hostname=?,version=?,token_hash=?,last_seen_at=now(),last_ip=?,uninstalled_at=NULL WHERE id=?",x.hostname(),x.version(),AgentAuth.hash(token),req.getRemoteAddr(),id);
    }
    return ResponseEntity.ok(new Models.Registered(id,token));
  }

  @PostMapping("/heartbeat")
  public ResponseEntity<?> heartbeat(@RequestHeader(value="Authorization",required=false)String h,@Valid @RequestBody Models.Heartbeat x){
    UUID id=auth.authenticate(h);if(id==null)return ResponseEntity.status(401).build();
    db.update("INSERT INTO agent_update_history(agent_id,from_version,to_version,event_type) SELECT id,version,?,'VERSION_CHANGED' FROM agent WHERE id=? AND version<>?",x.version(),id,x.version());
    db.update("UPDATE agent SET version=?,last_seen_at=now() WHERE id=?",x.version(),id);
    // Agent 0.3.0: 관리자가 승인한 유효한 제거가 있으면 알려 준다(구버전 Agent는 이 필드를 무시).
    var approved=db.queryForList("SELECT id,expires_at FROM agent_uninstall_request WHERE agent_id=? AND status='APPROVED' AND (expires_at IS NULL OR expires_at>now()) ORDER BY decided_at DESC LIMIT 1",id);
    var body=new LinkedHashMap<String,Object>(); body.put("serverTime",OffsetDateTime.now());
    // Agent 0.3.1+: 보호는 서버 정책을 받은 뒤(정상 통신 확인 후)에만 적용하고, false면 기본 권한으로 되돌린다.
    body.put("protection",removalProtection);
    if(!approved.isEmpty())body.put("uninstall",Map.of("approved",true,"requestId",approved.getFirst().get("id")));
    // Agent 0.3.7: 관리자가 요청한 서브넷 ARP 스캔(필요할 때만). 이 Agent가 속한 서브넷의 대기 요청 1건을 넘긴다(구버전 Agent는 무시).
    var scan=network.claimScan(id); if(scan!=null)body.put("scan",scan);
    return ResponseEntity.ok(body);
  }

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Set<String> STAGE_RESULTS = Set.of("PRECHECK:PASSED","PRECHECK:BLOCKED","POSTCHECK:INSTALLED","POSTCHECK:ROLLED_BACK","POSTCHECK:FAILED");

  /**
   * Agent 0.3.1: 설치·업데이트 전 보안 점검(PRECHECK)과 설치 후 점검(POSTCHECK) 보고. 업데이트 차단·롤백·실패는 업데이트 이력에도 남긴다.
   */
  /** Agent 0.3.7: 서브넷 ARP 스캔 결과(또는 실패 사유) 보고. 요청을 가져간 Agent만 보고할 수 있다. */
  @PostMapping("/network-scan")
  public ResponseEntity<?> networkScan(@RequestHeader(value="Authorization",required=false)String h,@Valid @RequestBody Models.ScanReport x){
    UUID id=auth.authenticate(h);if(id==null)return ResponseEntity.status(401).build();
    int code=network.finishScan(id,x);
    return code==200?ResponseEntity.ok(Map.of("status","ok")):ResponseEntity.status(code).build();
  }

  @PostMapping("/install-report")
  public ResponseEntity<?> installReport(@RequestHeader(value="Authorization",required=false)String h,@Valid @RequestBody Models.InstallReport x,HttpServletRequest req) throws JsonProcessingException{
    UUID id=auth.authenticate(h);if(id==null)return ResponseEntity.status(401).build();
    if(!STAGE_RESULTS.contains(x.stage()+":"+x.result()))return ResponseEntity.unprocessableEntity().body(Map.of("error","result does not match stage"));
    String checks=JSON.writeValueAsString(x.checks()==null?List.of():x.checks());
    Long rid=db.queryForObject("INSERT INTO agent_install_report(agent_id,kind,stage,result,from_version,to_version,checks,summary,checked_at,remote_ip) VALUES(?,?,?,?,?,?,?::jsonb,?,?,?) RETURNING id",
        Long.class,id,x.kind(),x.stage(),x.result(),x.fromVersion(),x.toVersion(),checks,x.summary(),x.checkedAt(),req.getRemoteAddr());
    String event=switch(x.result()){case "BLOCKED"->"UPDATE_BLOCKED";case "ROLLED_BACK"->"UPDATE_ROLLED_BACK";case "FAILED"->"UPDATE_FAILED";default->null;};
    if(event!=null)db.update("INSERT INTO agent_update_history(agent_id,from_version,to_version,event_type) VALUES(?,?,?,?)",id,x.fromVersion(),x.toVersion(),event);
    return ResponseEntity.status(201).body(Map.of("id",rid));
  }

  /** Agent 0.3.0: PC의 제거 도구가 보낸 제거 요청. 열린 요청이 있으면 그것을 돌려준다(중복 생성 안 함). */
  @Transactional
  @PostMapping("/uninstall/request")
  public ResponseEntity<?> uninstallRequest(@RequestHeader(value="Authorization",required=false)String h,@Valid @RequestBody Models.UninstallRequest x){
    UUID id=auth.authenticate(h);if(id==null)return ResponseEntity.status(401).build();
    var open=db.queryForList("SELECT id,status FROM agent_uninstall_request WHERE agent_id=? AND status IN ('REQUESTED','APPROVED') ORDER BY requested_at DESC LIMIT 1",id);
    if(!open.isEmpty())return ResponseEntity.ok(Map.of("requestId",open.getFirst().get("id"),"status",open.getFirst().get("status")));
    String reason=x.reason()==null||x.reason().isBlank()?"사유 미입력":x.reason().trim();
    Long rid=db.queryForObject("INSERT INTO agent_uninstall_request(agent_id,status,source,reason,requested_by) VALUES(?,'REQUESTED','DEVICE',?,?) RETURNING id",Long.class,id,reason,x.requestedBy());
    db.update("INSERT INTO asset_management_history(asset_id,action,changed_by,details) SELECT id,'UNINSTALL_REQUESTED',?,? FROM asset WHERE agent_id=?",
        Objects.toString(x.requestedBy(),"PC"),"Agent 제거 요청: "+reason,id);
    return ResponseEntity.status(201).body(Map.of("requestId",rid,"status","REQUESTED"));
  }

  /** Agent 0.3.0: 승인 또는 제거 코드로 제거를 시작하기 직전의 보고. 장치 토큰을 폐기해 이후 통신을 막는다(재설치는 새 등록). */
  @Transactional
  @PostMapping("/uninstall/complete")
  public ResponseEntity<?> uninstallComplete(@RequestHeader(value="Authorization",required=false)String h,@Valid @RequestBody Models.UninstallComplete x){
    UUID id=auth.authenticate(h);if(id==null)return ResponseEntity.status(401).build();
    int n=x.requestId()==null?0:db.update("UPDATE agent_uninstall_request SET status='COMPLETED',completed_at=now() WHERE id=? AND agent_id=? AND status='APPROVED'",x.requestId(),id);
    if(n==0)db.update("INSERT INTO agent_uninstall_request(agent_id,status,source,reason,completed_at) VALUES(?,'COMPLETED',?,?,now())",id,"CODE".equals(x.method())?"CODE":"ADMIN","CODE".equals(x.method())?"관리자 발급 제거 코드로 제거":"승인된 제거");
    db.update("INSERT INTO asset_management_history(asset_id,action,changed_by,details) SELECT id,'AGENT_UNINSTALLED','agent',? FROM asset WHERE agent_id=?",
        "CODE".equals(x.method())?"Agent 제거 완료(관리자 발급 제거 코드)":"Agent 제거 완료(관리자 승인)",id);
    db.update("UPDATE agent SET uninstalled_at=now(),token_hash=? WHERE id=?","uninstalled:"+UUID.randomUUID(),id);
    return ResponseEntity.ok(Map.of("status","COMPLETED"));
  }

  @Transactional
  @PostMapping("/inventory")
  public ResponseEntity<?> inventory(@RequestHeader(value="Authorization",required=false)String h,@Valid @RequestBody Models.Inventory x){
    UUID agent=auth.authenticate(h);if(agent==null)return ResponseEntity.status(401).build();
    var ids=db.query("SELECT id FROM asset WHERE agent_id=?",(r,n)->r.getObject(1,UUID.class),agent);
    UUID id=ids.isEmpty()?UUID.randomUUID():ids.getFirst();
    db.update("""
        INSERT INTO asset(id,agent_id,hostname,serial_no,manufacturer,model,device_uuid,domain_name,domain_joined,
          username,department,os_name,os_version,os_build,os_architecture,os_installed_at,last_boot_at,
          cpu_name,cpu_cores,cpu_logical_processors,memory_bytes,bios_version,ip_address,mac_address,
          bitlocker_enabled,firewall_enabled,antivirus_status,tpm_present,tpm_enabled,tpm_version,secure_boot_enabled)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        ON CONFLICT(agent_id) DO UPDATE SET hostname=excluded.hostname,serial_no=excluded.serial_no,
          manufacturer=excluded.manufacturer,model=excluded.model,device_uuid=excluded.device_uuid,
          domain_name=excluded.domain_name,domain_joined=excluded.domain_joined,username=excluded.username,
          department=excluded.department,os_name=excluded.os_name,os_version=excluded.os_version,
          os_build=excluded.os_build,os_architecture=excluded.os_architecture,os_installed_at=excluded.os_installed_at,
          last_boot_at=excluded.last_boot_at,cpu_name=excluded.cpu_name,cpu_cores=excluded.cpu_cores,
          cpu_logical_processors=excluded.cpu_logical_processors,memory_bytes=excluded.memory_bytes,
          bios_version=excluded.bios_version,ip_address=excluded.ip_address,mac_address=excluded.mac_address,
          bitlocker_enabled=excluded.bitlocker_enabled,firewall_enabled=excluded.firewall_enabled,
          antivirus_status=excluded.antivirus_status,tpm_present=excluded.tpm_present,tpm_enabled=excluded.tpm_enabled,
          tpm_version=excluded.tpm_version,secure_boot_enabled=excluded.secure_boot_enabled,last_seen_at=now(),updated_at=now()
        """,id,agent,x.hostname(),x.serialNo(),x.manufacturer(),x.model(),x.deviceUuid(),x.domainName(),x.domainJoined(),
        x.username(),x.department(),x.osName(),x.osVersion(),x.osBuild(),x.osArchitecture(),x.osInstalledAt(),x.lastBootAt(),
        x.cpuName(),x.cpuCores(),x.cpuLogicalProcessors(),x.memoryBytes(),x.biosVersion(),x.ipAddress(),x.macAddress(),
        x.bitlockerEnabled(),x.firewallEnabled(),x.antivirusStatus(),x.tpmPresent(),x.tpmEnabled(),x.tpmVersion(),x.secureBootEnabled());
    db.update("DELETE FROM asset_disk WHERE asset_id=?",id);
    if(x.disks()!=null)x.disks().forEach(d->db.update("INSERT INTO asset_disk(asset_id,name,filesystem,total_bytes,free_bytes)VALUES(?,?,?,?,?)",id,d.name(),d.filesystem(),d.totalBytes(),d.freeBytes()));
    db.update("DELETE FROM asset_software WHERE asset_id=?",id);
    int softwareCount=x.software()==null?0:x.software().size();
    if(x.software()!=null)x.software().stream().limit(softwareLimit).forEach(s->db.update("INSERT INTO asset_software(asset_id,name,version,publisher,install_date)VALUES(?,?,?,?,?)",id,s.name(),s.version(),s.publisher(),s.installDate()));
    // CR-023: 상한 초과는 무경고 절삭 대신 수집 건수·절삭 여부를 저장한다.
    db.update("UPDATE asset SET software_count=?,software_truncated=? WHERE id=?",softwareCount,softwareCount>softwareLimit,id);
    if(x.peripherals()!=null)syncPeripherals(id,x.peripherals());
    if(x.usbDevices()!=null)syncUsbDevices(id,x.usbDevices());
    // 0.3.5: 서브넷·이웃(ARP)·프린터. 실패해도 인벤토리 저장은 유지한다(수동 수집 정보라 다음 주기에 다시 온다).
    if(x.network()!=null)network.syncSafely(agent,id,x.network());
    // 0.2.14: 수집 실패 사유(원격 진단). 정상 수집이면 지운다.
    db.update("UPDATE asset SET collection_errors=? WHERE id=?",x.collectionErrors()==null||x.collectionErrors().isEmpty()?null:truncate(String.join(" | ",x.collectionErrors()),2000),id);
    db.update("UPDATE agent SET last_seen_at=now() WHERE id=?",agent);
    return ResponseEntity.accepted().body(Map.of("assetId",id));
  }

  /** Agent 0.2.13: 주변기기 목록을 교체하되 계속 연결된 장치의 최초 확인 시각을 유지하고, 추가·제거를 관리 이력에 남긴다. */
  private void syncPeripherals(UUID assetId,List<Models.Peripheral> list){
    var previous=db.queryForList("SELECT device_type,name,manufacturer,model,serial_no,first_seen_at FROM asset_peripheral WHERE asset_id=?",assetId);
    boolean collectedBefore=Boolean.TRUE.equals(db.queryForObject("SELECT peripherals_collected_at IS NOT NULL FROM asset WHERE id=?",Boolean.class,assetId));
    Map<String,Object> firstSeen=new HashMap<>();Map<String,String> before=new LinkedHashMap<>();
    for(var r:previous){
      String k=peripheralKey((String)r.get("device_type"),(String)r.get("manufacturer"),(String)r.get("model"),(String)r.get("serial_no"),(String)r.get("name"));
      firstSeen.putIfAbsent(k,r.get("first_seen_at"));
      before.put(k,describe((String)r.get("device_type"),(String)r.get("name"),(String)r.get("serial_no")));
    }
    Map<String,String> after=new LinkedHashMap<>();
    db.update("DELETE FROM asset_peripheral WHERE asset_id=?",assetId);
    for(var p:list){
      String k=peripheralKey(p.type(),p.manufacturer(),p.model(),p.serialNo(),p.name());
      after.put(k,describe(p.type(),p.name(),p.serialNo()));
      db.update("""
          INSERT INTO asset_peripheral(asset_id,device_type,name,manufacturer,model,serial_no,connection,vendor_id,product_id,manufacture_year,size_inches,device_id,first_seen_at)
          VALUES(?,?,?,?,?,?,?,?,?,?,?,?,coalesce(?::timestamptz,now()))
          """,assetId,p.type(),p.name(),p.manufacturer(),p.model(),p.serialNo(),p.connection(),p.vendorId(),p.productId(),p.manufactureYear(),p.sizeInches(),p.deviceId(),firstSeen.get(k));
    }
    String details=changeDetails(before,after);
    if(collectedBefore&&details!=null)db.update("INSERT INTO asset_management_history(asset_id,action,changed_by,details) VALUES(?,'PERIPHERAL_CHANGED','agent',?)",assetId,details);
    db.update("UPDATE asset SET peripherals_collected_at=now() WHERE id=?",assetId);
  }

  /**
   * Agent 0.2.14: USB 장치를 (자산, 장치 인스턴스 ID) 기준으로 누적한다. 이번 보고에 없는 장치는 삭제하지 않고 present=false로 남겨
   * PC에서 과거 기록이 정리된 뒤에도 서버 이력이 유지된다. 이전에 USB를 보고한 자산에서 처음 보는 저장장치·휴대폰은 관리 이력에 남긴다.
   */
  private void syncUsbDevices(UUID assetId,List<Models.UsbDevice> list){
    boolean collectedBefore=Boolean.TRUE.equals(db.queryForObject("SELECT usb_collected_at IS NOT NULL FROM asset WHERE id=?",Boolean.class,assetId));
    db.update("UPDATE asset_usb_device SET present=false WHERE asset_id=?",assetId);
    var added=new ArrayList<String>();
    for(var u:list){
      Boolean inserted=db.queryForObject("""
          INSERT INTO asset_usb_device(asset_id,device_id,category,name,manufacturer,vendor_id,product_id,serial_no,device_class,service,present,first_install_at,last_arrival_at,last_removal_at)
          VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
          ON CONFLICT(asset_id,device_id) DO UPDATE SET category=excluded.category,name=excluded.name,manufacturer=excluded.manufacturer,
            vendor_id=excluded.vendor_id,product_id=excluded.product_id,serial_no=excluded.serial_no,device_class=excluded.device_class,service=excluded.service,
            present=excluded.present,first_install_at=coalesce(asset_usb_device.first_install_at,excluded.first_install_at),
            last_arrival_at=coalesce(excluded.last_arrival_at,asset_usb_device.last_arrival_at),last_removal_at=coalesce(excluded.last_removal_at,asset_usb_device.last_removal_at),
            last_reported_at=now()
          RETURNING (xmax=0)
          """,Boolean.class,assetId,u.deviceId(),u.category(),u.name(),u.manufacturer(),u.vendorId(),u.productId(),u.serialNo(),u.deviceClass(),u.service(),
          Boolean.TRUE.equals(u.present()),u.firstInstallAt(),u.lastArrivalAt(),u.lastRemovalAt());
      if(collectedBefore&&Boolean.TRUE.equals(inserted)&&("STORAGE".equals(u.category())||"MOBILE".equals(u.category())))
        added.add(("STORAGE".equals(u.category())?"USB 저장장치 ":"휴대기기 ")+u.name()+(u.serialNo()==null?"":" (S/N "+u.serialNo()+")"));
    }
    if(!added.isEmpty())db.update("INSERT INTO asset_management_history(asset_id,action,changed_by,details) VALUES(?,'USB_DEVICE_FIRST_SEEN','agent',?)",assetId,truncate("새 USB 장치 연결 기록: "+String.join(", ",added),2000));
    db.update("UPDATE asset SET usb_collected_at=now() WHERE id=?",assetId);
  }

  static String truncate(String text,int max){return text.length()>max?text.substring(0,max-3)+"...":text;}

  /** 장치 식별: 모델(EDID 코드·VID/PID)+시리얼. 둘 다 없을 때만 이름을 쓴다 — Agent가 표시 이름을 개선해도 가짜 연결/분리 이력이 생기지 않도록(0.2.16). */
  static String peripheralKey(String type,String manufacturer,String model,String serial,String name){
    return String.join("|",type,Objects.toString(model,""),Objects.toString(serial,""),model==null&&serial==null?Objects.toString(name,""):"").toLowerCase(Locale.ROOT);
  }
  static String describe(String type,String name,String serial){
    String label=switch(Objects.toString(type,"")){case "MONITOR"->"모니터";case "KEYBOARD"->"키보드";case "MOUSE"->"마우스";default->"장치";};
    return label+" "+name+(serial==null?"":" (S/N "+serial+")");
  }
  /** 추가·제거된 장치 설명. 변경이 없으면 null. */
  static String changeDetails(Map<String,String> before,Map<String,String> after){
    var added=after.entrySet().stream().filter(e->!before.containsKey(e.getKey())).map(Map.Entry::getValue).toList();
    var removed=before.entrySet().stream().filter(e->!after.containsKey(e.getKey())).map(Map.Entry::getValue).toList();
    if(added.isEmpty()&&removed.isEmpty())return null;
    var parts=new ArrayList<String>();
    if(!added.isEmpty())parts.add("주변기기 연결: "+String.join(", ",added));
    if(!removed.isEmpty())parts.add("주변기기 분리: "+String.join(", ",removed));
    String text=String.join(" / ",parts);
    return truncate(text,2000);
  }
}
