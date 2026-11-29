# Evaluate the lab's Vagrantfile without Vagrant or libvirt.
require "json"
require "ostruct"

class VmConfig < OpenStruct
  def define(name)
    node = self.class.new
    yield node
    Vagrant.nodes[name] = node.libvirt.memory
  end

  def vm = self
  def ssh = self[:ssh] ||= OpenStruct.new

  def provider(name)
    raise "Unexpected provider: #{name}" unless name == :libvirt
    yield libvirt
  end

  def libvirt = self[:libvirt] ||= OpenStruct.new

  def synced_folder(*) = nil
  def network(*) = nil
  def provision(*) = nil
end

module Vagrant
  def self.nodes = @nodes ||= {}

  def self.configure(_version)
    yield VmConfig.new
  end
end

load File.expand_path("../../infra/Vagrantfile", __dir__)
puts JSON.generate(Vagrant.nodes)
