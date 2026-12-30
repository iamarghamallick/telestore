package com.argha.telestore.controller;

import com.argha.telestore.security.CustomUserDetails;
import com.argha.telestore.service.VaultSharing;
import com.argha.telestore.service.VaultChunks;
import com.argha.telestore.service.VaultSharing.*;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/vault/sharing")
public class VaultSharingController {
    private final VaultSharing shares;
    private final VaultChunks chunks;
    public VaultSharingController(VaultSharing shares, VaultChunks chunks){
        this.shares=shares;
        this.chunks=chunks;
    }

    @ModelAttribute
    public void noCache(HttpServletResponse response){response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");}

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Void> status(ResponseStatusException e){return ResponseEntity.status(e.getStatusCode()).build();}
    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public void duplicate(){}
    @ExceptionHandler(org.springframework.web.ErrorResponseException.class)
    public ResponseEntity<Void> badRequest(org.springframework.web.ErrorResponseException e){
        return ResponseEntity.status(e.getStatusCode()).build();
    }
    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public void failure(){}

    public record Address(String email){}
    public record Rename(String alias){}

    @GetMapping("/identity")
    public Identity identity(@AuthenticationPrincipal CustomUserDetails u){return shares.identity(u.getUserId());}
    @PostMapping("/identity")
    public void publish(@AuthenticationPrincipal CustomUserDetails u,@RequestBody Identity keys){
        shares.publish(u.getUserId(),keys);
    }
    @PostMapping("/lookup")
    public Contact lookup(@AuthenticationPrincipal CustomUserDetails u,@RequestBody Address a){
        return shares.lookup(u.getUserId(),a.email());
    }
    @GetMapping("/targets")
    public List<Access> targets(@AuthenticationPrincipal CustomUserDetails u){return shares.targets(u.getUserId());}
    @PostMapping("/targets")
    public Access create(@AuthenticationPrincipal CustomUserDetails u,@RequestBody Create create){
        return shares.create(u.getUserId(),create);
    }
    @DeleteMapping("/targets/{id}")
    public void remove(@AuthenticationPrincipal CustomUserDetails u,@PathVariable String id){
        shares.remove(u.getUserId(),id);
    }
    @PostMapping("/targets/{id}/grants")
    public Access grant(@AuthenticationPrincipal CustomUserDetails u,@PathVariable String id,@RequestBody Invite invite){
        return shares.invite(u.getUserId(),id,invite);
    }
    @PutMapping("/targets/{id}/grants/{grant}")
    public Access change(@AuthenticationPrincipal CustomUserDetails u,@PathVariable String id,
            @PathVariable String grant,@RequestParam Role role){
        return shares.permission(u.getUserId(),id,grant,role);
    }
    @DeleteMapping("/targets/{id}/grants/{grant}")
    public Access revoke(@AuthenticationPrincipal CustomUserDetails u,@PathVariable String id,@PathVariable String grant){
        return shares.permission(u.getUserId(),id,grant,null);
    }

    @GetMapping("/inbox")
    public List<Delivery> inbox(@AuthenticationPrincipal CustomUserDetails u){return shares.inbox(u.getUserId());}
    @GetMapping("/inbox/{grant}/{file}")
    public ResponseEntity<byte[]> download(@AuthenticationPrincipal CustomUserDetails u,
            @PathVariable String grant,@PathVariable String file, @RequestParam(required=false) Integer part){
        return binary(part==null ? shares.download(u.getUserId(),null,grant,file)
                : chunks.download(shares.fileOwner(u.getUserId(),null,grant,file),file,part));
    }
    @PatchMapping("/inbox/{grant}/{file}")
    public void rename(@AuthenticationPrincipal CustomUserDetails u,@PathVariable String grant,
            @PathVariable String file,@RequestBody Rename body){
        shares.rename(u.getUserId(),null,grant,file,body.alias());
    }

    @GetMapping("/link/{grant}")
    public Delivery link(@RequestHeader("X-Share-Link") String token,@PathVariable String grant){
        return shares.link(token,grant);
    }
    @GetMapping("/link/{grant}/{file}")
    public ResponseEntity<byte[]> publicFile(@RequestHeader("X-Share-Link") String token,
            @PathVariable String grant,@PathVariable String file, @RequestParam(required=false) Integer part){
        return binary(part==null ? shares.download(null,token,grant,file)
                : chunks.download(shares.fileOwner(null,token,grant,file),file,part));
    }
    @PatchMapping("/link/{grant}/{file}")
    public void publicRename(@RequestHeader("X-Share-Link") String token,@PathVariable String grant,
            @PathVariable String file,@RequestBody Rename body){
        shares.rename(null,token,grant,file,body.alias());
    }
    private ResponseEntity<byte[]> binary(byte[] bytes){
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=vault.enc").body(bytes);
    }
}
