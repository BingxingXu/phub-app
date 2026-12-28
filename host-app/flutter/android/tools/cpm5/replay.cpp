// Standalone Android replay using the app's loader and sampling chain.
#include "../../app/src/main/cpp/llm.cpp"
#include <chrono>
#include <iostream>
using Clock = std::chrono::steady_clock;
double ms(Clock::time_point start) {
    return std::chrono::duration<double, std::milli>(Clock::now()-start).count();
}
int main(int argc, char **argv) {
    if (argc != 4) return 1;
    bool mini = std::string(argv[2]) == "mini";
    auto start = Clock::now();
    load(argv[1]);
    std::cerr << "load_ms=" << ms(start) << std::endl;
    auto vocab = llama_model_get_vocab(model);
    std::string key, system, user;
    while (std::getline(std::cin,key,'\t') && std::getline(std::cin,system,'\t') && std::getline(std::cin,user)) {
        std::replace(user.begin(),user.end(),'\1','\n');
        std::replace(system.begin(),system.end(),'\1','\n');
        std::string input = mini ? "<s>" : "";
        input += "<|im_start|>system\n"+system+"<|im_end|>\n<|im_start|>user\n"+user+
                 "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n";
        start = Clock::now();
        llama_memory_clear(llama_get_memory(ctx), true);
        llama_token ids[4096];
        int n = llama_tokenize(vocab,input.data(),input.size(),ids,4096,true,true);
        if (n<=0 || n>4032 || (mini && ids[0]!=llama_vocab_bos(vocab))) return 2;
        for(int j=0;j<n;j+=256)
            if(llama_decode(ctx,llama_batch_get_one(ids+j,std::min(n-j,256)))) return 3;
        bool exact = key.find("choice")==0;
        auto chain = phub::sampler(vocab,exact,nullptr,n,std::stoul(argv[3]),
            mini ? phub::Profile::MiniCPM : phub::Profile::QwenGame);
        double first=0,last=0;
        std::string output;
        int i=0;
        for(;i<(exact?16:64);++i) {
            auto token = llama_sampler_sample(chain.get(),ctx,-1);
            if(llama_vocab_is_eog(vocab,token)) break;
            char buf[1024];
            int len = llama_token_to_piece(vocab,token,buf,sizeof(buf),0,false);
            if(len<0) return 4;
            output.append(buf,len);
            last=ms(start);
            if(i==0) first=last;
            if(llama_decode(ctx,llama_batch_get_one(&token,1))) return 5;
        }
        double total=ms(start);
        for(char &c:output) if(c=='\n'||c=='\t'||c=='\r') c=' ';
        std::cout<<argv[2]<<'\t'<<argv[3]<<'\t'<<key<<'\t'<<n<<'\t'<<i<<'\t'<<first<<'\t'
                 <<(i>1?1000*(i-1)/(last-first):0)<<'\t'<<total<<'\t'<<output<<std::endl;
    }
    release();
}
