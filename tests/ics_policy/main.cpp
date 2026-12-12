#include "share_policy.h"
#include "share_reply.h"
#include <cassert>
#include <iostream>
#include <vector>
// Adapted for GCC 16 -Werror=dangling-pointer=: the assert() macros previously
// bound const-ref parameters to unnamed brace temporaries, which newer GCC
// flags at -Werror. Named locals keep identical semantics.
int main(){
using namespace sharing;
const std::string s=kTunnelGuid,d="output",f="foreign";
const std::vector<Member> empty_map;
assert(PlanStart(empty_map,s,d)==StartPlan::Create);std::cout<<"PASS ICS clean start allowed\n";
const std::vector<Member> owned_pair{{s,0},{d,1}};
assert(PlanStart(owned_pair,s,d)==StartPlan::ExternalSame);std::cout<<"PASS external identical pair remains unowned\n";
const std::vector<Member> foreign_out{{f,0},{d,1}};
const std::vector<Member> foreign_two{{f,0},{"foreign2",1}};
assert(PlanStart(foreign_out,s,d)==StartPlan::Conflict);assert(PlanStart(foreign_two,s,d)==StartPlan::Conflict);std::cout<<"PASS foreign two-adapter sharing not disabled\n";
const std::vector<Member> reversed{{s,1},{d,0}};
const std::vector<Member> tunnel_only{{s,0}};
assert(PlanStart(reversed,s,d)==StartPlan::Conflict);assert(PlanStart(tunnel_only,s,d)==StartPlan::Conflict);assert(PlanStart(empty_map,s,s)==StartPlan::Conflict);std::cout<<"PASS wrong direction, partial pair and self-pair rejected\n";
assert(MayStop(owned_pair,s,d));const std::vector<Member> dest_only{{d,1}};assert(MayStop(dest_only,s,d));assert(!MayStop(foreign_out,s,d));assert(!MayStop(reversed,s,d));std::cout<<"PASS rollback only touches owned pair\n";
assert(!OwnsStart(false,L"Success",L"On"));assert(!OwnsStart(true,L"Success",L"Off"));assert(!OwnsStart(true,L"Pending",L"On"));assert(OwnsStart(true,L"Success",L"On"));std::cout<<"PASS WinRT ownership needs completion + Success + On\n";
assert(Tag(L"Noise STATE:On\r\nSTATE:Off\r\n",L"STATE:")==L"Off");std::string v;assert(Hex(L"E4B8AD",v)&&v=="\xe4\xb8\xad");assert(!Hex(L"F",v));assert(!Hex(L"XZ",v));std::cout<<"PASS tagged output and UTF8 hex credential decoding\n";
}
