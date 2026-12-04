//go:build linux

package security

import "syscall"

// aclXattrs — где Linux хранит наследуемые права: POSIX ACL по умолчанию и NFSv4 ACL (ZFS, TrueNAS).
var aclXattrs = []string{"system.posix_acl_default", "system.nfs4_acl_xdr", "system.nfs4_acl"}

// ManagedByACL сообщает, наследуют ли новые файлы папки права из её ACL.
func ManagedByACL(dir string) bool {
	for _, name := range aclXattrs {
		if n, err := syscall.Getxattr(dir, name, nil); err == nil && n > 0 {
			return true
		}
	}
	return false
}
