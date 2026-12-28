#import <Foundation/Foundation.h>
#include "../../rig.h"
#include "mac-probe.h"
#include "llama.h"
#include <iostream>
#include <vector>
#include <memory>

static NSString *infer(NSString *prompt) {
    const char *path = getenv("PHUB_RIG_GGUF");
    if (!path || !prompt || [prompt containsString:@"<|"]) return nil;
    llama_backend_init();
    auto mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    std::unique_ptr<llama_model,decltype(&llama_model_free)> model(llama_model_load_from_file(path,mp),llama_model_free);
    if (!model) return nil;
    auto cp = llama_context_default_params();
    cp.n_ctx = 2048;
    cp.n_batch = 512;
    cp.n_threads = cp.n_threads_batch = 4;
    std::unique_ptr<llama_context,decltype(&llama_free)> ctx(llama_init_from_model(model.get(),cp),llama_free);
    if (!ctx) return nil;
    auto vocab = llama_model_get_vocab(model.get());
    std::string text = "<|im_start|>user\n";
    text += prompt.UTF8String;
    text += "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n";
    std::vector<llama_token> ids(512);
    int n = llama_tokenize(vocab,text.data(),text.size(),ids.data(),ids.size(),true,true);
    if (n <= 0 || llama_decode(ctx.get(),llama_batch_get_one(ids.data(),n))) return nil;
    std::unique_ptr<llama_sampler,decltype(&llama_sampler_free)> sampler(llama_sampler_init_greedy(),llama_sampler_free);
    std::string result;
    for (int i=0;i<64;i++) {
        auto token = llama_sampler_sample(sampler.get(),ctx.get(),-1);
        if (llama_vocab_is_eog(vocab,token)) break;
        char piece[512];
        int len = llama_token_to_piece(vocab,token,piece,sizeof(piece),0,false);
        if (len<0 || llama_decode(ctx.get(),llama_batch_get_one(&token,1))) return nil;
        result.append(piece,len);
    }
    return [NSString stringWithUTF8String:result.c_str()];
}

static NSDictionary *parse(const uint8_t *data,size_t n) {
    id value = [NSJSONSerialization JSONObjectWithData:[NSData dataWithBytes:data length:n] options:0 error:nil];
    return [value isKindOfClass:NSDictionary.class] ? value : nil;
}

static ptrdiff_t exchange(void *ctx,const uint8_t *data,size_t len,uint8_t *out,size_t cap) {
    @autoreleasepool {
        auto &probe=*static_cast<Probe *>(ctx);
        NSDictionary *req = parse(data,len);
        if (probe.local) {
            if (![req[@"op"] isEqual:@"model"]) return -1;
            NSString *answer = infer([req[@"body"][@"messages"] lastObject][@"content"]);
            if (!answer.length) return -1;
            NSData *encoded = [NSJSONSerialization dataWithJSONObject:@{@"local":answer} options:0 error:nil];
            if (encoded.length>cap) return -1;
            memcpy(out,encoded.bytes,encoded.length);
            return encoded.length;
        }
        if ([req[@"op"] isEqual:@"tool"]) {
            NSDictionary *result=probe.call(req);
            if (!result || [result[@"score"] intValue]!=7 || [result[@"revision"] intValue]!=1) return -1;
            [probe.js[@"revoke"] callWithArguments:@[]];
            if (probe.call(req)) return -1;
            NSData *encoded=[NSJSONSerialization dataWithJSONObject:result options:0 error:nil];
            if (encoded.length>cap) return -1;
            memcpy(out,encoded.bytes,encoded.length);
            return encoded.length;
        }
        if ([req[@"op"] isEqual:@"play"] || [req[@"op"] isEqual:@"flush"]) {
            if ([req[@"op"] isEqual:@"flush"]) probe.flush();
            else if (!probe.enqueue(req[@"data"])) return -1;
            memcpy(out,"{}",2);
            return 2;
        }
        std::cout.write((const char *)data,len) << std::endl;
        std::string line;
        if (!std::getline(std::cin,line) || line.size()>cap) return -1;
        memcpy(out,line.data(),line.size());
        return line.size();
    }
}

int rigProbe() {
    std::vector<uint8_t> out(RigLimit);
    std::string line;
    while (std::getline(std::cin,line)) {
        @autoreleasepool {
            auto input = (const uint8_t *)line.data();
            if (line.size()>RigLimit) return 1;
            Probe probe;
            NSString *mode=parse(input,line.size())[@"mode"];
            probe.local = [mode isEqual:@"local"];
            if ([mode isEqual:@"score"] && !probe.install()) return 3;
            if ([mode isEqual:@"voice"] && !probe.openAudio()) return 4;
            auto n = phub_rig_run(input,line.size(),&probe,exchange,out.data(),out.size());
            if (n<=0) return 2;
            NSMutableDictionary *r=[parse(out.data(),n) mutableCopy];
            if (probe.js) {
                r[@"reads"]=[probe.js[@"reads"] toNumber];
                r[@"revoked"]=[probe.js[@"revoked"] toNumber];
            }
            if (probe.engine) {
                r[@"frames"]=@(probe.frames);
                r[@"flushes"]=@(probe.flushes);
            }
            NSData *json=[NSJSONSerialization dataWithJSONObject:r options:0 error:nil];
            std::cout << "{\"op\":\"done\",\"result\":" << std::string((const char *)json.bytes,json.length) << "}" << std::endl;
        }
    }
    return 0;
}
