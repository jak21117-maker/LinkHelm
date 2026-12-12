#pragma once
#include <string>
#include <cstdint>
namespace sharing {
inline std::wstring Tag(const std::wstring& text,const wchar_t* label) {
    const std::wstring tag(label);size_t pos=0;
    while((pos=text.find(tag,pos))!=std::wstring::npos && pos && text[pos-1]!=L'\n') ++pos;
    if(pos==std::wstring::npos) return {};
    const auto start=pos+tag.size(),end=text.find(L'\n',start);
    auto value=text.substr(start,end==std::wstring::npos?end:end-start);
    if(!value.empty() && value.back()==L'\r')value.pop_back();
    return value;
}
inline bool Hex(const std::wstring& text,std::string& out) {
    auto digit=[](wchar_t c)->int {return c>=L'0'&&c<=L'9'?c-L'0':c>=L'A'&&c<=L'F'?c-L'A'+10:c>=L'a'&&c<=L'f'?c-L'a'+10:-1;};
    if(text.empty() || text.size()>4096 || text.size()%2) return false;
    std::string v;v.reserve(text.size()/2);
    for(size_t i=0;i<text.size();i+=2){int a=digit(text[i]),b=digit(text[i+1]);if(a<0||b<0)return false;v.push_back(static_cast<char>(16*a+b));}
    out=std::move(v);return true;
}
// A result status alone does not confer ownership. On must also be observed.
inline bool OwnsStart(bool completed,const std::wstring& result,const std::wstring& state) {
    return completed && result==L"Success" && state==L"On";
}
}
