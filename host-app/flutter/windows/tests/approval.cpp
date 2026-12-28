#include "../helpers/lynx_approval.h"
#include <cassert>
#include <fstream>
#include <iostream>
#include <openssl/evp.h>
#include <openssl/ecdsa.h>
#include <openssl/x509.h>

using namespace phub::approval;
// Convert the same fixed-width signature passed to CNG back through OpenSSL
// for an independent check on hosts without the Windows API.
struct TestCrypto {
  static std::string Digest(std::string_view data) {
    unsigned char bytes[32];
    assert(EVP_Digest(data.data(),data.size(),bytes,nullptr,EVP_sha256(),nullptr)==1);
    return Hex(bytes,32);
  }
  static bool Verify(const Point& point,std::string_view text,const Signature& sig) {
    std::vector<unsigned char> der = {0x30,0x59,0x30,0x13,6,7,0x2a,0x86,0x48,0xce,0x3d,2,1,
                                     6,8,0x2a,0x86,0x48,0xce,0x3d,3,1,7,3,0x42,0,4};
    der.insert(der.end(),point.begin(),point.end());
    const unsigned char* ptr=der.data();
    auto* key=d2i_PUBKEY(nullptr,&ptr,static_cast<long>(der.size()));
    assert(key);
    auto* pair=ECDSA_SIG_new();
    assert(ECDSA_SIG_set0(pair,BN_bin2bn(sig.data(),32,nullptr),BN_bin2bn(sig.data()+32,32,nullptr)));
    unsigned char* signature=nullptr;
    int count=i2d_ECDSA_SIG(pair,&signature);
    assert(count>0);
    auto* ctx=EVP_MD_CTX_new();
    assert(EVP_DigestVerifyInit(ctx,nullptr,EVP_sha256(),nullptr,key)==1);
    bool ok=EVP_DigestVerify(ctx,signature,count,reinterpret_cast<const unsigned char*>(text.data()),text.size())==1;
    EVP_MD_CTX_free(ctx);
    OPENSSL_free(signature);
    ECDSA_SIG_free(pair);
    EVP_PKEY_free(key);
    return ok;
  }
};

int main(int argc,char** argv) {
  assert(argc==3);
  std::ifstream wrong(argv[2]);
  std::string mismatch;
  std::getline(wrong,mismatch);
  assert(!mismatch.empty() && !Check<TestCrypto>("sample",mismatch,1900000000));
  std::ifstream input(argv[1]);
  std::string receipt;
  std::getline(input,receipt);
  const std::string release="bbbbbbbb-1111-2222-3333-444444444444",build="cccccccc-1111-2222-3333-444444444444";
  const std::string data("new\0data\n",9);
  const auto file=receipt+"\n"+data;
  constexpr int64_t now=1900000000;
  assert(phub::packages::MarketTarget("aaaaaaaa-1111-2222-3333-444444444444","")=="sample");
  assert(phub::packages::Market("sample"));
  auto grant=Check<TestCrypto>("sample",receipt,now);
  assert(grant && grant->Matches(release,build,{TestCrypto::Digest(data),9}));
  assert(!grant->Matches(build,release,{TestCrypto::Digest(data),9}));
  assert(!grant->Matches(release,build,{TestCrypto::Digest(data),8}));
  assert(!Check<TestCrypto>("sample",receipt,now-2));
  assert(!Check<TestCrypto>("sample",receipt,1900086400));
  assert(!Check<TestCrypto>("other",receipt,now));
  assert(!Check<TestCrypto>("unknown",receipt,now));
  assert(Unpack<TestCrypto>("sample",file,now)==data);
  assert(Unpack<TestCrypto>("sample",file+"!",now).empty());
  assert(Unpack<TestCrypto>("sample",receipt+"\n"+std::string(9,'x'),now).empty());
  const std::pair<std::string,int> entry{TestCrypto::Digest(data),9};
  assert(Admit<TestCrypto>("sample",release,build,entry,receipt,now));
  assert(!Admit<TestCrypto>("sample",build,release,entry,receipt,now));
  assert(!Admit<TestCrypto>("other",release,build,entry,receipt,now));
  const auto copy=Resolve<TestCrypto>("sample",file,now);
  assert(copy && copy->replacement && copy->script==data);
  assert(copy->Matches(entry));
  assert(!copy->Matches({TestCrypto::Digest("old"),3}));
  const auto old=Resolve<TestCrypto>("sample","old",now);
  assert(old && !old->replacement && old->script=="old");
  assert(!Resolve<TestCrypto>("sample",data,now));
  assert(!Resolve<TestCrypto>("sample",file,1900086400));
  assert(!Resolve<TestCrypto>("other",file,now));
  for (size_t i=0;i<receipt.size();++i) {
    auto changed=receipt;
    changed[i]=changed[i]=='A'?'B':'A';
    assert(!Check<TestCrypto>("sample",changed,now));
  }
  std::cout<<"PASS Windows detached approval, binary payload, signature, identity and time bounds\n";
}
