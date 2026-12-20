package dev.clipsplatform.data.ingestconfig.mapping;

// 테스트 매핑 문서: 형식마다 하나. 값은 문서용 예약 주소(RFC 5737)와 가짜 장비 이름이다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonParseException;

final class MappingFixtures {

    private MappingFixtures() {
    }

    static MappingDocument read(String json) {
        try {
            return MappingDocument.read(Json.parse(json), "/mapping");
        } catch (JsonParseException | MappingDocument.ShapeException e) {
            throw new AssertionError("테스트 문서가 깨졌다: " + json, e);
        }
    }

    private static String doc(String format, String options, String fields, String activity) {
        return """
                {"ocsf_version":"1.10.0","format":"%s",%s
                 "identification":{"conditions":[{"kind":"listener","field":null,"value":"udp:514"}],"priority":100},
                 "source":{"vendor_name":"Example","product_name":"Gateway","log_name":null,"event_code_from":null},
                 "event_class":{"class_uid":4001,"activity":%s},
                 "fields":[%s],
                 "unlisted_fields":"unmapped"}
                """.formatted(format, options, activity, fields);
    }

    static final String CONST_ACTIVITY = "{\"mode\":\"const\",\"activity_id\":6,\"from\":null,\"values\":null}";

    /** kv: 시각·주소·포트·조치(사전)·합계·카테고리 필드·경로만·버림. */
    static String kv() {
        return doc("kv", "\"format_options\":{\"envelope\":\"auto\",\"kv_pair_separator\":\" \"},", """
                {"from":["time"],"disposition":"promote","target_path":"time","flat_name":"event_time","transform":"time","time_format":"epoch_s","timezone":"UTC"},
                {"from":["src"],"disposition":"promote","target_path":"src_endpoint.ip","flat_name":"src_ip","transform":"copy"},
                {"from":["spt"],"disposition":"promote","target_path":"src_endpoint.port","flat_name":"src_port","transform":"copy"},
                {"from":["dst"],"disposition":"promote","target_path":"dst_endpoint.ip","flat_name":"dst_ip","transform":"copy"},
                {"from":["act"],"disposition":"promote","target_path":"action","flat_name":"action","transform":"dict","dict_values":{"ACCEPT":"allow","DROP":"deny"},"on_unknown":"keep_raw"},
                {"from":["proto"],"disposition":"promote","target_path":"connection_info.protocol_num","flat_name":"proto","transform":"dict","dict_table":"proto_labels"},
                {"from":["sent","rcvd"],"disposition":"promote","target_path":"traffic.bytes","flat_name":"bytes","transform":"sum"},
                {"from":["sent"],"disposition":"promote","target_path":"traffic.bytes_out","flat_name":"tx_bytes","transform":"copy"},
                {"from":["zone"],"disposition":"path_only","target_path":"src_endpoint.zone","flat_name":"zone","transform":"copy"},
                {"from":["note"],"disposition":"unmapped","transform":"copy"},
                {"from":["secret"],"disposition":"drop","transform":"copy"}
                """, CONST_ACTIVITY);
    }

    static String csv() {
        return doc("csv", "\"format_options\":{\"envelope\":\"none\",\"csv_delimiter\":\",\",\"csv_quote\":\"double\"},", """
                {"from":["col_1"],"disposition":"promote","target_path":"time","flat_name":"event_time","transform":"time","time_format":"epoch_ms"},
                {"from":["col_3"],"disposition":"promote","target_path":"src_endpoint.ip","flat_name":"src_ip","transform":"copy"},
                {"from":["col_4"],"disposition":"unmapped","transform":"copy"}
                """, CONST_ACTIVITY);
    }

    static String json() {
        return doc("json", "\"format_options\":{\"envelope\":\"none\",\"json_arrays\":\"index\",\"json_max_depth\":8},", """
                {"from":["ts"],"disposition":"promote","target_path":"time","flat_name":"event_time","transform":"time","time_format":"epoch_ms"},
                {"from":["client.ip"],"disposition":"promote","target_path":"src_endpoint.ip","flat_name":"src_ip","transform":"copy"},
                {"from":["outcome"],"disposition":"unmapped","transform":"copy"}
                """, "{\"mode\":\"field\",\"activity_id\":null,\"from\":\"event\",\"values\":{\"open\":1,\"close\":2}}");
    }

    static String cef() {
        return doc("cef", "\"format_options\":{\"envelope\":\"auto\"},", """
                {"from":["rt"],"disposition":"promote","target_path":"time","flat_name":"event_time","transform":"time","time_format":"epoch_ms"},
                {"from":["src"],"disposition":"promote","target_path":"src_endpoint.ip","flat_name":"src_ip","transform":"copy"},
                {"from":["cef.name"],"disposition":"unmapped","transform":"copy"}
                """, CONST_ACTIVITY);
    }

    static String leef() {
        return doc("leef", "\"format_options\":{\"envelope\":\"auto\"},", """
                {"from":["devTime"],"disposition":"promote","target_path":"time","flat_name":"event_time","transform":"time","time_format":"epoch_ms"},
                {"from":["src"],"disposition":"promote","target_path":"src_endpoint.ip","flat_name":"src_ip","transform":"copy"},
                {"from":["leef.event_id"],"disposition":"unmapped","transform":"copy"}
                """, CONST_ACTIVITY);
    }
}
