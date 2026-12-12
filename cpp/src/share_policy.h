#pragma once
#include <string>
#include <vector>
namespace sharing {
inline constexpr char kTunnelGuid[] = "F4E4A1B2-9C3D-4E5F-8A7B-6C5D4E3F2A1B";
struct Member { std::string guid; long type; };
enum class StartPlan { Create, ExternalSame, Conflict };
inline bool MayStop(const std::vector<Member>& active,const std::string& source,const std::string& output) {
    if(source.empty()||output.empty()||source==output)return false;
    bool src=false,dst=false;
    for(auto& m:active) {
        if(m.guid==source&&m.type==0&&!src) src=true;
        else if(m.guid==output&&m.type==1&&!dst) dst=true;
        else return false;
    }
    return true;
}
inline StartPlan PlanStart(const std::vector<Member>& active,const std::string& source,const std::string& output) {
    if(!MayStop(active,source,output))return StartPlan::Conflict;
    if(active.empty())return StartPlan::Create;
    return active.size()==2?StartPlan::ExternalSame:StartPlan::Conflict;
}
}
